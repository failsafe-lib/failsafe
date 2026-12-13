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

import dev.failsafe.CircuitBreaker;
import org.testng.annotations.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

import static dev.failsafe.internal.InternalTesting.stateFor;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

/**
 * Results and transitions that belong to a state the breaker has already left must not move the
 * breaker or hand back permits that state never gave out. See
 * https://github.com/failsafe-lib/failsafe/issues/408
 */
@Test
public class CircuitBreakerStaleStateTest {
  /**
   * An execution admitted while closed that finishes while half-open must not release a
   * half-open permit, which would let more trials run than the half-open capacity.
   */
  public void successFromBeforeHalfOpenDoesNotReleaseTrialPermit() throws Exception {
    CircuitBreaker<Object> breaker = CircuitBreaker.builder()
      .withFailureThreshold(1)
      .withSuccessThreshold(2)
      .withDelay(Duration.ZERO)
      .build();

    // A slow execution is admitted while closed, on this thread
    assertTrue(breaker.tryAcquirePermit());

    // Another execution fails, opening the breaker, then a trial is admitted half-open
    AtomicBoolean trialAdmitted = new AtomicBoolean();
    Thread other = new Thread(() -> {
      breaker.recordFailure();
      trialAdmitted.set(breaker.tryAcquirePermit());
    });
    other.start();
    other.join();
    assertTrue(breaker.isHalfOpen());
    assertTrue(trialAdmitted.get());

    // The slow execution finishes. It never took a half-open permit, so only one of the
    // two trial permits remains: one more trial may run, but not two.
    breaker.recordSuccess();
    assertTrue(breaker.tryAcquirePermit());
    assertFalse(breaker.tryAcquirePermit());
  }

  /**
   * A success recorded into a half-open state that has already opened the breaker must not
   * close it again.
   */
  public void staleHalfOpenSuccessDoesNotCloseBreaker() {
    CircuitBreaker<Object> breaker = CircuitBreaker.ofDefaults();
    breaker.halfOpen();
    CircuitState<Object> halfOpenState = stateFor(breaker);

    halfOpenState.recordFailure(null);
    assertTrue(breaker.isOpen());

    halfOpenState.recordSuccess();
    assertTrue(breaker.isOpen());
  }

  /**
   * A failure recorded into a closed state the breaker has since left and returned to a new
   * closed state must not open the new state on the old state's failure count.
   */
  public void staleClosedFailureDoesNotOpenNewClosedState() {
    CircuitBreaker<Object> breaker = CircuitBreaker.builder()
      .withFailureThreshold(2)
      .withDelay(Duration.ZERO)
      .build();
    CircuitState<Object> closedState = stateFor(breaker);
    closedState.recordFailure(null);

    breaker.open();
    breaker.close();
    assertTrue(breaker.isClosed());

    closedState.recordFailure(null);
    assertTrue(breaker.isClosed());
  }

  /**
   * A call that saw an open state whose delay had elapsed must not half-open a newer open
   * state before its own delay has elapsed.
   */
  public void staleOpenStateDoesNotHalfOpenNewOpenState() throws Exception {
    CircuitBreaker<Object> breaker = CircuitBreaker.builder()
      .withDelay(Duration.ofMillis(100))
      .build();
    breaker.open();
    CircuitState<Object> openState = stateFor(breaker);

    // The first open state's delay elapses, a trial runs and fails, opening the breaker again
    Thread.sleep(150);
    breaker.halfOpen();
    breaker.open();
    assertTrue(breaker.isOpen());

    assertFalse(openState.tryAcquirePermit());
    assertTrue(breaker.isOpen());
  }
}
