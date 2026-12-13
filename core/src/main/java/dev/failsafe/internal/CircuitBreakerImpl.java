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

import dev.failsafe.*;
import dev.failsafe.event.CircuitBreakerStateChangedEvent;
import dev.failsafe.event.EventListener;
import dev.failsafe.spi.DelayablePolicy;
import dev.failsafe.spi.FailurePolicy;
import dev.failsafe.spi.PolicyExecutor;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A {@link CircuitBreaker} implementation.
 *
 * @param <R> result type
 * @author Jonathan Halterman
 * @see CircuitBreakerBuilder
 * @see CircuitBreakerOpenException
 */
public class CircuitBreakerImpl<R> implements CircuitBreaker<R>, FailurePolicy<R>, DelayablePolicy<R> {
  private final CircuitBreakerConfig<R> config;

  /** Writes guarded by "this" */
  protected final AtomicReference<CircuitState<R>> state = new AtomicReference<>();

  /**
   * States that admitted executions via {@link #tryAcquirePermit()} on the current thread, most
   * recent first. A recorded result is applied to the state that admitted the execution, so a
   * result from before a transition cannot move the breaker from its new state or release a
   * permit the admitting state never gave out, such as a half-open trial permit for an execution
   * that was admitted while closed. Results recorded without a preceding permit acquisition on
   * the thread are applied to the current state.
   */
  private final ThreadLocal<Deque<CircuitState<R>>> acquiredStates = new ThreadLocal<>();

  public CircuitBreakerImpl(CircuitBreakerConfig<R> config) {
    this.config = config;
    state.set(new ClosedState<>(this));
  }

  @Override
  public CircuitBreakerConfig<R> getConfig() {
    return config;
  }

  @Override
  public boolean tryAcquirePermit() {
    CircuitState<R> admittingState = acquirePermitState();
    if (admittingState == null)
      return false;

    Deque<CircuitState<R>> acquired = acquiredStates.get();
    if (acquired == null) {
      acquired = new ArrayDeque<>();
      acquiredStates.set(acquired);
    }
    acquired.push(admittingState);
    return true;
  }

  /**
   * Tries to acquire a permit, returning the state that admitted the execution, or {@code null}
   * if no permit could be acquired. The admitting state is read and its permit taken while
   * holding the transition lock, so the returned state is the one that was current when the
   * permit was taken.
   */
  protected CircuitState<R> acquirePermitState() {
    synchronized (this) {
      return state.get().tryAcquirePermit() ? state.get() : null;
    }
  }

  /**
   * Returns the state that admitted the execution whose result is being recorded on this thread,
   * or the current state if the execution was not admitted via {@link #tryAcquirePermit()} on
   * this thread.
   */
  private CircuitState<R> recordingState() {
    Deque<CircuitState<R>> acquired = acquiredStates.get();
    if (acquired == null || acquired.isEmpty())
      return state.get();

    CircuitState<R> admittingState = acquired.pop();
    if (acquired.isEmpty())
      acquiredStates.remove();
    return admittingState;
  }

  @Override
  public void close() {
    transitionTo(State.CLOSED, config.getCloseListener(), null);
  }

  @Override
  public State getState() {
    return state.get().getState();
  }

  @Override
  public int getExecutionCount() {
    return state.get().getStats().getExecutionCount();
  }

  @Override
  public Duration getRemainingDelay() {
    return state.get().getRemainingDelay();
  }

  @Override
  public long getFailureCount() {
    return state.get().getStats().getFailureCount();
  }

  @Override
  public int getFailureRate() {
    return state.get().getStats().getFailureRate();
  }

  @Override
  public int getSuccessCount() {
    return state.get().getStats().getSuccessCount();
  }

  @Override
  public int getSuccessRate() {
    return state.get().getStats().getSuccessRate();
  }

  @Override
  public void halfOpen() {
    transitionTo(State.HALF_OPEN, config.getHalfOpenListener(), null);
  }

  @Override
  public boolean isClosed() {
    return State.CLOSED.equals(getState());
  }

  @Override
  public boolean isHalfOpen() {
    return State.HALF_OPEN.equals(getState());
  }

  @Override
  public boolean isOpen() {
    return State.OPEN.equals(getState());
  }

  @Override
  public void open() {
    transitionTo(State.OPEN, config.getOpenListener(), null);
  }

  @Override
  public void recordFailure() {
    recordExecutionFailure(null);
  }

  @Override
  public void recordException(Throwable exception) {
    recordResult(null, exception);
  }

  @Override
  public void recordResult(R result) {
    recordResult(result, null);
  }

  @Override
  public void recordSuccess() {
    recordingState().recordSuccess();
  }

  /**
   * Records a success for an execution admitted by {@code admittingState}, or for the current
   * state if {@code admittingState} is {@code null}.
   */
  protected void recordSuccess(CircuitState<R> admittingState) {
    (admittingState != null ? admittingState : state.get()).recordSuccess();
  }

  @Override
  public String toString() {
    return getState().toString();
  }

  protected void recordResult(R result, Throwable exception) {
    if (isFailure(result, exception))
      recordingState().recordFailure(null);
    else
      recordingState().recordSuccess();
  }

  /**
   * Transitions to the {@code newState} if not already in that state and calls any associated event listener.
   */
  protected void transitionTo(State newState, EventListener<CircuitBreakerStateChangedEvent> listener,
    ExecutionContext<R> context) {
    transitionTo(null, newState, listener, context);
  }

  /**
   * Transitions to the {@code newState} if not already in that state and calls any associated event listener.
   * When {@code fromState} is not {@code null}, the transition only happens while {@code fromState} is still the
   * current state, so a state the breaker has already left cannot move it again: a stale half-open state cannot
   * close a breaker its trial failure opened, a stale closed state cannot open a newer closed state on its old
   * failure count, and a stale open state cannot half-open a newer open state before its delay has elapsed.
   */
  protected void transitionTo(CircuitState<R> fromState, State newState,
    EventListener<CircuitBreakerStateChangedEvent> listener, ExecutionContext<R> context) {
    boolean transitioned = false;
    State currentState;

    synchronized (this) {
      currentState = getState();
      if ((fromState == null || state.get() == fromState) && !getState().equals(newState)) {
        switch (newState) {
          case CLOSED:
            state.set(new ClosedState<>(this));
            break;
          case OPEN:
            Duration computedDelay = computeDelay(context);
            state.set(new OpenState<>(this, state.get(), computedDelay != null ? computedDelay : config.getDelay()));
            break;
          case HALF_OPEN:
            state.set(new HalfOpenState<>(this));
            break;
        }
        transitioned = true;
      }
    }

    if (transitioned && listener != null) {
      try {
        listener.accept(new CircuitBreakerStateChangedEvent(currentState));
      } catch (Throwable ignore) {
      }
    }
  }

  /**
   * Records an execution failure.
   */
  protected void recordExecutionFailure(ExecutionContext<R> context) {
    recordingState().recordFailure(context);
  }

  /**
   * Records a failure for an execution admitted by {@code admittingState}, or for the current
   * state if {@code admittingState} is {@code null}, and considers the {@code context} when
   * computing the delay before the circuit breaker will transition to half open.
   */
  protected void recordExecutionFailure(CircuitState<R> admittingState, ExecutionContext<R> context) {
    (admittingState != null ? admittingState : state.get()).recordFailure(context);
  }

  /**
   * Opens the circuit breaker and considers the {@code context} when computing the delay before the circuit breaker
   * will transition to half open.
   */
  protected void open(ExecutionContext<R> context) {
    transitionTo(State.OPEN, config.getOpenListener(), context);
  }

  /**
   * Opens the circuit breaker if {@code fromState} is still the current state.
   */
  protected void open(CircuitState<R> fromState, ExecutionContext<R> context) {
    transitionTo(fromState, State.OPEN, config.getOpenListener(), context);
  }

  /**
   * Closes the circuit breaker if {@code fromState} is still the current state.
   */
  protected void close(CircuitState<R> fromState) {
    transitionTo(fromState, State.CLOSED, config.getCloseListener(), null);
  }

  /**
   * Half-opens the circuit breaker if {@code fromState} is still the current state.
   */
  protected void halfOpen(CircuitState<R> fromState) {
    transitionTo(fromState, State.HALF_OPEN, config.getHalfOpenListener(), null);
  }

  @Override
  public PolicyExecutor<R> toExecutor(int policyIndex) {
    return new CircuitBreakerExecutor<>(this, policyIndex);
  }
}
