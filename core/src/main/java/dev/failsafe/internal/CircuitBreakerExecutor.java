/*
 * Copyright 2018 the original author or authors.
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

import dev.failsafe.CircuitBreakerOpenException;
import dev.failsafe.ExecutionContext;
import dev.failsafe.spi.ExecutionResult;
import dev.failsafe.spi.PolicyExecutor;
import dev.failsafe.CircuitBreaker;

/**
 * A PolicyExecutor that handles failures according to a {@link CircuitBreaker}.
 *
 * @param <R> result type
 * @author Jonathan Halterman
 */
public class CircuitBreakerExecutor<R> extends PolicyExecutor<R> {
  private final CircuitBreakerImpl<R> circuitBreaker;

  /**
   * The state that admitted the latest attempt. {@code null} if results are recorded without an attempt. Attempts that
   * overlap, which takes a retry inside of a timeout inside of another retry, share it.
   */
  private volatile CircuitState<R> admittedBy;

  public CircuitBreakerExecutor(CircuitBreakerImpl<R> circuitBreaker, int policyIndex) {
    super(circuitBreaker, policyIndex);
    this.circuitBreaker = circuitBreaker;
  }

  @Override
  protected ExecutionResult<R> preExecute() {
    admittedBy = circuitBreaker.admit();
    return admittedBy != null ?
      null :
      ExecutionResult.exception(new CircuitBreakerOpenException(circuitBreaker));
  }

  @Override
  public void onSuccess(ExecutionResult<R> result) {
    recordingState().recordSuccess();
  }

  @Override
  protected ExecutionResult<R> onFailure(ExecutionContext<R> context, ExecutionResult<R> result) {
    recordingState().recordFailure(context);
    return result;
  }

  /**
   * An attempt without a result says nothing about the health of the system, so it only gives its permit back.
   */
  @Override
  protected void onNoResult() {
    recordingState().releasePermit();
  }

  /**
   * An attempt that was admitted before a transition says nothing about the state after it, and has no permit of that
   * state to release. So its result goes to the state that admitted it.
   */
  private CircuitState<R> recordingState() {
    CircuitState<R> admittedBy = this.admittedBy;
    return admittedBy != null ? admittedBy : circuitBreaker.state.get();
  }
}
