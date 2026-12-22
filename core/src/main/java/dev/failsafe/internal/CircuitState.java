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

import dev.failsafe.CircuitBreaker.State;
import dev.failsafe.CircuitBreakerConfig;
import dev.failsafe.CircuitBreakerOpenException;
import dev.failsafe.ExecutionContext;

import java.time.Duration;

/**
 * The state of a circuit.
 *
 * @param <R> result type
 * @author Jonathan Halterman
 */
abstract class CircuitState<R> {
  final CircuitBreakerImpl<R> breaker;
  final CircuitBreakerConfig<R> config;
  volatile CircuitStats stats;

  CircuitState(CircuitBreakerImpl<R> breaker, CircuitStats stats) {
    this.breaker = breaker;
    this.config = breaker.getConfig();
    this.stats = stats;
  }

  public Duration getRemainingDelay() {
    return Duration.ZERO;
  }

  public CircuitStats getStats() {
    return stats;
  }

  public abstract State getState();

  public void recordFailure(ExecutionContext<R> context) {
    Runnable notification;
    synchronized (this) {
      stats.recordFailure();
      notification = checkThreshold(context);
      releasePermit();
    }
    notification.run();
  }

  public void recordSuccess() {
    Runnable notification;
    synchronized (this) {
      stats.recordSuccess();
      notification = checkThreshold(null);
      releasePermit();
    }
    notification.run();
  }

  public void handleConfigChange() {
  }

  /**
   * Transitions the circuit breaker if a threshold is met. Returns the call of the event listener, which the caller has
   * to run after it released its locks, since a listener may wait for another execution.
   */
  Runnable checkThreshold(ExecutionContext<R> context) {
    return CircuitBreakerImpl.NO_NOTIFICATION;
  }

  boolean tryAcquirePermit() {
    return admit() != null;
  }

  /**
   * Tries to acquire a permit. Returns the state that gave it, which is a newer one if this state had to transition
   * first, else {@code null}.
   */
  abstract CircuitState<R> admit();

  void releasePermit() {
  }
}