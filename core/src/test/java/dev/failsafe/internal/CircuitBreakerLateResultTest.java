/*
 * Copyright 2016 the original author or authors.
 *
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
import dev.failsafe.CircuitBreaker;
import dev.failsafe.Failsafe;
import dev.failsafe.RetryPolicy;
import org.testng.annotations.Test;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static dev.failsafe.internal.InternalTesting.stateFor;
import static dev.failsafe.testing.Testing.ignoreExceptions;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

/**
 * Tests results and transitions that come from a state that the circuit breaker has already left. See
 * https://github.com/failsafe-lib/failsafe/issues/408.
 */
@Test(timeOut = 20000)
public class CircuitBreakerLateResultTest {
  /** An execution through Failsafe that runs until it is told to end. */
  static class Call {
    final CountDownLatch started = new CountDownLatch(1);
    final CountDownLatch end = new CountDownLatch(1);
    final Thread thread;

    Call(CircuitBreaker<Object> breaker) throws Exception {
      thread = new Thread(() -> Failsafe.with(breaker).run(() -> {
        started.countDown();
        end.await();
      }));
      thread.setDaemon(true);
      thread.start();
      started.await();
    }

    void end() throws Exception {
      end.countDown();
      thread.join();
    }
  }

  private static void runInThread(Runnable runnable) throws Exception {
    Thread thread = new Thread(runnable);
    thread.start();
    thread.join();
  }

  /**
   * Asserts that an execution that was admitted while closed does not release a half-open permit or count as a trial.
   */
  public void shouldNotReleaseHalfOpenPermitForExecutionAdmittedWhileClosed() throws Exception {
    // Given
    CircuitBreaker<Object> breaker = CircuitBreaker.builder().withSuccessThreshold(2).withDelay(Duration.ZERO).build();
    Call slow = new Call(breaker);
    breaker.open();
    Call trial = new Call(breaker);
    assertTrue(breaker.isHalfOpen());

    // When
    slow.end();

    // Then
    assertEquals(breaker.getSuccessCount(), 0);
    assertTrue(breaker.tryAcquirePermit());
    assertFalse(breaker.tryAcquirePermit());
    trial.end();
  }

  /**
   * Asserts that a trial that fails keeps the circuit breaker open when another trial of that state succeeds later.
   */
  public void shouldStayOpenWhenHalfOpenStateRecordsLateSuccess() {
    // Given
    CircuitBreaker<Object> breaker = CircuitBreaker.ofDefaults();
    breaker.halfOpen();
    CircuitState<Object> halfOpen = stateFor(breaker);
    halfOpen.recordFailure(null);

    // When
    halfOpen.recordSuccess();

    // Then
    assertTrue(breaker.isOpen());
  }

  /**
   * Asserts that the failures of an earlier closed state don't open a new one.
   */
  public void shouldStayClosedWhenEarlierClosedStateRecordsLateFailure() {
    // Given
    CircuitBreaker<Object> breaker = CircuitBreaker.builder().withFailureThreshold(2).build();
    CircuitState<Object> closed = stateFor(breaker);
    closed.recordFailure(null);
    breaker.open();
    breaker.close();

    // When
    closed.recordFailure(null);

    // Then
    assertTrue(breaker.isClosed());
  }

  /**
   * Asserts that an open state whose delay is over doesn't end the delay of a newer one.
   */
  public void shouldStayOpenWhenEarlierOpenStateIsAskedForPermit() {
    // Given an open state without a delay, and a newer one with a delay
    CircuitBreakerImpl<Object> breaker = (CircuitBreakerImpl<Object>) CircuitBreaker.ofDefaults();
    CircuitState<Object> earlier = new OpenState<>(breaker, stateFor(breaker), Duration.ZERO);
    breaker.open();

    // When / Then
    assertFalse(earlier.tryAcquirePermit());
    assertTrue(breaker.isOpen());
  }

  /**
   * Asserts that a retry is recorded in the state that admitted the retry, not the first attempt.
   */
  public void shouldRecordRetryInTheStateThatAdmittedIt() {
    // Given
    CircuitBreaker<Object> breaker = CircuitBreaker.builder().withSuccessThreshold(2).withDelay(Duration.ZERO).build();
    RetryPolicy<Object> retryPolicy = RetryPolicy.builder().withMaxRetries(1).build();
    AtomicInteger attempts = new AtomicInteger();

    // When
    Failsafe.with(retryPolicy, breaker).run(() -> {
      if (attempts.incrementAndGet() == 1) {
        breaker.open();
        throw new IllegalStateException();
      }
    });

    // Then
    assertTrue(breaker.isHalfOpen());
    assertEquals(breaker.getSuccessCount(), 1);
    assertEquals(breaker.getFailureCount(), 0);
  }

  /**
   * Asserts that the result of an async execution goes to the state that admitted it, whichever thread records it.
   */
  public void shouldRecordAsyncExecutionInTheStateThatAdmittedIt() throws Exception {
    // Given
    CircuitBreaker<Object> breaker = CircuitBreaker.builder().withSuccessThreshold(2).withDelay(Duration.ZERO).build();
    CompletableFuture<AsyncExecution<Object>> execution = new CompletableFuture<>();
    CompletableFuture<Object> future = Failsafe.with(breaker).getAsyncExecution(execution::complete);
    AsyncExecution<Object> slow = execution.get();
    breaker.open();
    assertTrue(breaker.tryAcquirePermit());

    // When
    runInThread(() -> slow.recordResult("slow"));

    // Then
    assertEquals(future.get(), "slow");
    assertEquals(breaker.getSuccessCount(), 0);
    assertTrue(breaker.tryAcquirePermit());
    assertFalse(breaker.tryAcquirePermit());
  }

  /**
   * Asserts that a result can be recorded by another thread than the one that acquired the permit, and that later
   * results still count.
   */
  public void shouldCountResultsRecordedByOtherThreads() throws Exception {
    // Given
    CircuitBreaker<Object> breaker = CircuitBreaker.ofDefaults();
    assertTrue(breaker.tryAcquirePermit());
    runInThread(breaker::recordSuccess);
    breaker.open();
    breaker.close();

    // When
    breaker.recordFailure();

    // Then
    assertTrue(breaker.isOpen());
  }

  /**
   * Asserts that a half-open listener can wait for another thread that uses the circuit breaker.
   */
  public void shouldNotBlockOtherThreadsWhileHalfOpenListenerRuns() {
    // Given
    AtomicReference<CircuitBreaker<Object>> breakerRef = new AtomicReference<>();
    AtomicBoolean acquiredInTime = new AtomicBoolean();
    CountDownLatch done = new CountDownLatch(1);
    CircuitBreaker<Object> breaker = CircuitBreaker.builder()
      .withSuccessThreshold(2)
      .withDelay(Duration.ZERO)
      .onHalfOpen(e -> {
        Thread thread = new Thread(() -> {
          breakerRef.get().tryAcquirePermit();
          done.countDown();
        });
        thread.setDaemon(true);
        thread.start();
        acquiredInTime.set(done.await(2, TimeUnit.SECONDS));
      })
      .build();
    breakerRef.set(breaker);
    breaker.open();

    // When
    breaker.tryAcquirePermit();

    // Then
    assertTrue(acquiredInTime.get());
  }

  /**
   * Asserts that a half-open state gives no permit once its trial failed and the circuit breaker is open again.
   */
  public void shouldNotAdmitFromHalfOpenStateThatWasLeft() {
    // Given
    CircuitBreaker<Object> breaker = CircuitBreaker.ofDefaults();
    breaker.halfOpen();
    CircuitState<Object> halfOpen = stateFor(breaker);
    assertTrue(breaker.tryAcquirePermit());
    breaker.recordFailure();
    assertTrue(breaker.isOpen());

    // When / Then
    assertFalse(halfOpen.tryAcquirePermit());
  }

  /**
   * Asserts that an open listener can wait for an execution that was admitted before the circuit breaker opened.
   */
  public void shouldNotBlockExecutionAdmittedWhileClosedWhileOpenListenerRuns() throws Exception {
    // Given
    AtomicReference<Call> slow = new AtomicReference<>();
    AtomicBoolean endedInTime = new AtomicBoolean();
    CircuitBreaker<Object> breaker = CircuitBreaker.builder().onOpen(e -> {
      slow.get().end.countDown();
      slow.get().thread.join(2000);
      endedInTime.set(!slow.get().thread.isAlive());
    }).build();
    slow.set(new Call(breaker));

    // When
    ignoreExceptions(() -> Failsafe.with(breaker).run(() -> {
      throw new IllegalStateException();
    }));

    // Then
    assertTrue(breaker.isOpen());
    assertTrue(endedInTime.get());
  }

  /**
   * Asserts that a close listener can wait for another trial of the half-open state.
   */
  public void shouldNotBlockOtherTrialWhileCloseListenerRuns() throws Exception {
    // Given
    AtomicReference<Call> slow = new AtomicReference<>();
    AtomicBoolean endedInTime = new AtomicBoolean();
    CircuitBreaker<Object> breaker = CircuitBreaker.builder()
      .withSuccessThreshold(1, 2)
      .withDelay(Duration.ZERO)
      .onClose(e -> {
        slow.get().end.countDown();
        slow.get().thread.join(2000);
        endedInTime.set(!slow.get().thread.isAlive());
      })
      .build();
    breaker.open();
    slow.set(new Call(breaker));

    // When
    Failsafe.with(breaker).run(() -> {
    });

    // Then
    assertTrue(breaker.isClosed());
    assertTrue(endedInTime.get());
  }
}
