/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License
 */
package dev.failsafe.internal;

import dev.failsafe.AsyncExecution;
import dev.failsafe.Bulkhead;
import dev.failsafe.CircuitBreaker;
import dev.failsafe.Failsafe;
import dev.failsafe.FailsafeExecutor;
import dev.failsafe.RateLimiter;
import dev.failsafe.RetryPolicy;
import dev.failsafe.spi.DefaultScheduledFuture;
import dev.failsafe.spi.Scheduler;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertThrows;
import static org.testng.Assert.assertTrue;

/**
 * Tests that a permit is given back when the async execution that acquired it never gets a result, such as when it is
 * cancelled before it starts.
 */
@Test(timeOut = 20000)
public class UnusedPermitTest {
  private ExecutorService pool;
  private CountDownLatch poolBusy;

  @BeforeMethod
  protected void beforeMethod() {
    pool = Executors.newFixedThreadPool(1);
    poolBusy = new CountDownLatch(1);
  }

  @AfterMethod
  protected void afterMethod() {
    poolBusy.countDown();
    pool.shutdownNow();
  }

  /** Returns a half-open breaker that admits one trial execution. */
  private static CircuitBreaker<Object> halfOpenBreaker() {
    CircuitBreaker<Object> breaker = CircuitBreaker.builder().withDelay(Duration.ofHours(1)).build();
    breaker.halfOpen();
    return breaker;
  }

  /** Keeps the only thread of the pool busy, so that executions have to wait. */
  private void blockPool() {
    pool.submit(() -> {
      poolBusy.await();
      return null;
    });
  }

  /** Frees the pool and waits until everything that was submitted to it is done. */
  private void drainPool() throws Exception {
    poolBusy.countDown();
    pool.submit(() -> null).get();
  }

  /** Asserts that the breaker is still half-open, with exactly one permit. */
  private static void assertOnePermit(CircuitBreaker<Object> breaker) {
    assertTrue(breaker.isHalfOpen());
    assertTrue(breaker.tryAcquirePermit());
    assertFalse(breaker.tryAcquirePermit());
  }

  private void assertPermitReleasedOnCancel(Function<FailsafeExecutor<Object>, CompletableFuture<Object>> execute)
    throws Exception {
    // Given
    CircuitBreaker<Object> breaker = halfOpenBreaker();
    blockPool();
    CompletableFuture<Object> future = execute.apply(Failsafe.with(breaker).with(pool));
    assertFalse(breaker.tryAcquirePermit());

    // When
    future.cancel(false);
    drainPool();

    // Then
    assertOnePermit(breaker);
  }

  public void shouldReleaseBreakerPermitWhenCancelledBeforeStart() throws Exception {
    assertPermitReleasedOnCancel(failsafe -> failsafe.getAsync(() -> "test"));
  }

  public void shouldReleaseBreakerPermitWhenStageCancelledBeforeStart() throws Exception {
    assertPermitReleasedOnCancel(failsafe -> failsafe.getStageAsync(() -> CompletableFuture.completedFuture("test")));
  }

  public void shouldReleaseBreakerPermitWhenAsyncExecutionCancelledBeforeStart() throws Exception {
    assertPermitReleasedOnCancel(failsafe -> failsafe.getAsyncExecution(exec -> exec.recordResult("test")));
  }

  /**
   * Asserts that the breaker recovers after the trial execution was cancelled in the queue.
   */
  public void shouldCloseBreakerAfterCancelledTrial() throws Exception {
    // Given
    CircuitBreaker<Object> breaker = halfOpenBreaker();
    FailsafeExecutor<Object> failsafe = Failsafe.with(breaker).with(pool);
    blockPool();
    failsafe.getAsync(() -> "test").cancel(false);
    drainPool();

    // When / Then
    assertEquals(failsafe.getAsync(() -> "test").get(), "test");
    assertTrue(breaker.isClosed());
  }

  public void shouldReleaseBreakerPermitWhenSchedulerRejects() {
    CircuitBreaker<Object> breaker = halfOpenBreaker();
    pool.shutdown();

    assertThrows(ExecutionException.class, () -> Failsafe.with(breaker).with(pool).getAsync(() -> "test").get());

    assertOnePermit(breaker);
  }

  private void assertPermitReleasedOnCancelDuringRetryDelay(
    Function<FailsafeExecutor<Object>, CompletableFuture<Object>> execute) throws Exception {
    // Given
    CircuitBreaker<Object> breaker = halfOpenBreaker();
    CountDownLatch retryScheduled = new CountDownLatch(1);
    RetryPolicy<Object> retryPolicy = RetryPolicy.builder()
      .withDelay(Duration.ofMinutes(1))
      .onRetryScheduled(e -> retryScheduled.countDown())
      .build();
    CompletableFuture<Object> future = execute.apply(Failsafe.with(breaker).compose(retryPolicy).with(pool));
    retryScheduled.await();
    drainPool();
    assertFalse(breaker.tryAcquirePermit());

    // When. This waits until the retry is scheduled, since the future is locked until then.
    future.cancel(false);

    // Then
    assertOnePermit(breaker);
  }

  public void shouldReleaseBreakerPermitWhenCancelledDuringRetryDelay() throws Exception {
    assertPermitReleasedOnCancelDuringRetryDelay(failsafe -> failsafe.getAsync(() -> {
      throw new IllegalStateException();
    }));
  }

  public void shouldReleaseBreakerPermitWhenAsyncExecutionCancelledDuringRetryDelay() throws Exception {
    assertPermitReleasedOnCancelDuringRetryDelay(
      failsafe -> failsafe.getAsyncExecution(exec -> exec.recordException(new IllegalStateException())));
  }

  public void shouldReleaseBreakerPermitWhenCancelledWhileWaitingForBulkhead() {
    CircuitBreaker<Object> breaker = halfOpenBreaker();
    Bulkhead<Object> bulkhead = Bulkhead.builder(1).withMaxWaitTime(Duration.ofMinutes(1)).build();
    assertTrue(bulkhead.tryAcquirePermit());

    Failsafe.with(breaker).compose(bulkhead).getAsync(() -> "test").cancel(false);

    assertOnePermit(breaker);
  }

  public void shouldReleaseBreakerPermitWhenCancelledWhileWaitingForRateLimiter() {
    CircuitBreaker<Object> breaker = halfOpenBreaker();
    RateLimiter<Object> limiter = RateLimiter.smoothBuilder(Duration.ofMinutes(1))
      .withMaxWaitTime(Duration.ofMinutes(5))
      .build();
    assertTrue(limiter.tryAcquirePermit());

    Failsafe.with(breaker).compose(limiter).getAsync(() -> "test").cancel(false);

    assertOnePermit(breaker);
  }

  /**
   * Asserts that an execution that is cancelled while it starts keeps its permit until its result is recorded.
   */
  public void shouldKeepPermitUntilResultOfStartedAsyncExecutionIsRecorded() throws Exception {
    // Given
    Bulkhead<Object> bulkhead = Bulkhead.of(1);
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch cancelled = new CountDownLatch(1);
    AtomicReference<AsyncExecution<Object>> execution = new AtomicReference<>();
    CompletableFuture<Object> future = Failsafe.with(bulkhead).with(pool).getAsyncExecution(exec -> {
      execution.set(exec);
      started.countDown();
      cancelled.await();
    });
    started.await();

    // When
    future.cancel(false);
    cancelled.countDown();
    pool.submit(() -> null).get();

    // Then
    assertFalse(bulkhead.tryAcquirePermit());
    execution.get().recordResult("test");
    assertTrue(bulkhead.tryAcquirePermit());
  }

  /**
   * Asserts the same for a retry that is cancelled while it starts.
   */
  public void shouldKeepPermitUntilResultOfStartedAsyncRetryIsRecorded() throws Exception {
    // Given
    Bulkhead<Object> bulkhead = Bulkhead.of(1);
    CountDownLatch retryStarted = new CountDownLatch(1);
    CountDownLatch cancelled = new CountDownLatch(1);
    AtomicReference<AsyncExecution<Object>> execution = new AtomicReference<>();
    CompletableFuture<Object> future = Failsafe.with(bulkhead)
      .compose(RetryPolicy.ofDefaults())
      .with(pool)
      .getAsyncExecution(exec -> {
        if (exec.isFirstAttempt()) {
          exec.recordException(new IllegalStateException());
        } else {
          execution.set(exec);
          retryStarted.countDown();
          cancelled.await();
        }
      });
    retryStarted.await();

    // When
    future.cancel(false);
    cancelled.countDown();
    pool.submit(() -> null).get();

    // Then
    assertFalse(bulkhead.tryAcquirePermit());
    execution.get().recordResult("test");
    assertTrue(bulkhead.tryAcquirePermit());
  }

  /**
   * Asserts that the permit is not given back twice if a scheduler runs an execution that was cancelled before it started.
   */
  public void shouldReleasePermitOnceWhenCancelledExecutionStillRuns() throws Exception {
    // Given
    CircuitBreaker<Object> breaker = CircuitBreaker.builder()
      .withDelay(Duration.ofHours(1))
      .withSuccessThreshold(2)
      .build();
    breaker.halfOpen();
    AtomicReference<Callable<?>> scheduled = new AtomicReference<>();
    Scheduler scheduler = (callable, delay, unit) -> {
      scheduled.set(callable);
      return new DefaultScheduledFuture<>();
    };
    CompletableFuture<Object> future = Failsafe.with(breaker)
      .with(scheduler)
      .getAsyncExecution(exec -> exec.recordResult("test"));

    // When
    future.cancel(false);
    scheduled.get().call();

    // Then
    assertTrue(breaker.tryAcquirePermit());
    assertTrue(breaker.tryAcquirePermit());
    assertFalse(breaker.tryAcquirePermit());
  }

  /**
   * Asserts that the result of a trial that is cancelled while it runs still counts, as before.
   */
  public void shouldRecordResultOfTrialCancelledWhileRunning() throws Exception {
    CircuitBreaker<Object> breaker = halfOpenBreaker();
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch cancelled = new CountDownLatch(1);
    CompletableFuture<Object> future = Failsafe.with(breaker).with(pool).getAsync(() -> {
      started.countDown();
      cancelled.await();
      return "test";
    });
    started.await();

    future.cancel(false);
    cancelled.countDown();
    pool.submit(() -> null).get();

    assertTrue(breaker.isClosed());
  }

  /**
   * Asserts that a permit goes back to the half-open state that gave it, not to a newer one.
   */
  public void shouldNotReleasePermitOfNewerState() throws Exception {
    // Given
    CircuitBreaker<Object> breaker = halfOpenBreaker();
    blockPool();
    CompletableFuture<Object> future = Failsafe.with(breaker).with(pool).getAsync(() -> "test");
    breaker.open();
    breaker.halfOpen();
    assertTrue(breaker.tryAcquirePermit());

    // When
    future.cancel(false);
    drainPool();

    // Then
    assertFalse(breaker.tryAcquirePermit());
  }

  public void shouldReleaseBulkheadPermitWhenCancelledBeforeStart() throws Exception {
    Bulkhead<Object> bulkhead = Bulkhead.of(1);
    blockPool();

    Failsafe.with(bulkhead).with(pool).getAsync(() -> "test").cancel(false);
    drainPool();

    assertTrue(bulkhead.tryAcquirePermit());
    assertFalse(bulkhead.tryAcquirePermit());
  }

  public void shouldReleaseBulkheadPermitWhenSchedulerRejects() {
    Bulkhead<Object> bulkhead = Bulkhead.of(1);
    pool.shutdown();

    assertThrows(ExecutionException.class, () -> Failsafe.with(bulkhead).with(pool).getAsync(() -> "test").get());

    assertTrue(bulkhead.tryAcquirePermit());
    assertFalse(bulkhead.tryAcquirePermit());
  }
}
