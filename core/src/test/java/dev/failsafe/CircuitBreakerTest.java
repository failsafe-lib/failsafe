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
package dev.failsafe;

import org.testng.annotations.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import static org.testng.Assert.*;

@Test
public class CircuitBreakerTest {
  public void shouldDefaultDelay() {
    CircuitBreaker<Object> breaker = CircuitBreaker.ofDefaults();
    Duration delay = breaker.getConfig().getDelay();
    assertEquals(delay, Duration.ofMinutes(1));
    assertNull(breaker.getConfig().getTimeSource());
    breaker.recordFailure();
    assertTrue(breaker.isOpen());
    Duration remainingDelay = breaker.getRemainingDelay();
    assertTrue(remainingDelay.compareTo(Duration.ZERO) > 0);
    assertTrue(remainingDelay.compareTo(delay) <= 0);
    assertFalse(breaker.tryAcquirePermit());
  }

  public void shouldUseTimeSourceForFailureRateThresholding() {
    // Given
    AtomicLong nanoTime = new AtomicLong(-1);
    Duration period = Duration.ofSeconds(30);
    Duration delay = Duration.ofSeconds(5);
    CircuitBreaker<Object> breaker = CircuitBreaker.builder()
      .withFailureRateThreshold(50, 2, period)
      .withDelay(delay)
      .withTimeSource(nanoTime::get)
      .build();

    // The first failure expires before the second one is recorded
    breaker.recordFailure();
    nanoTime.addAndGet(period.plusSeconds(1).toNanos());
    breaker.recordFailure();
    assertTrue(breaker.isClosed());
    assertEquals(breaker.getExecutionCount(), 1);

    // A new result reaches the execution threshold with a 50% failure rate
    breaker.recordSuccess();
    assertTrue(breaker.isOpen());
    assertEquals(breaker.getFailureRate(), 50);
    assertEquals(breaker.getRemainingDelay(), delay);

    nanoTime.addAndGet(delay.toNanos());
    assertTrue(breaker.tryAcquirePermit());
    assertTrue(breaker.isHalfOpen());
  }

  public void shouldKeepFirstFailureAfterFullWindowReset() {
    AtomicLong nanoTime = new AtomicLong();
    CircuitBreaker<Object> breaker = CircuitBreaker.builder()
      .withFailureRateThreshold(50, 2, Duration.ofSeconds(30))
      .withTimeSource(nanoTime::get)
      .build();

    nanoTime.set(Duration.ofSeconds(3).toNanos());
    breaker.recordFailure();
    nanoTime.set(Duration.ofSeconds(36).toNanos());
    breaker.recordFailure();
    assertTrue(breaker.isClosed());
    assertEquals(breaker.getExecutionCount(), 1);
    assertEquals(breaker.getFailureCount(), 1);

    nanoTime.set(Duration.ofSeconds(39).toNanos());
    breaker.recordSuccess();
    assertEquals(breaker.getExecutionCount(), 2);
    assertEquals(breaker.getFailureRate(), 50);
    assertTrue(breaker.isOpen());
  }

  public void shouldRestartDelayAndFailureWindowAcrossTrials() {
    AtomicLong nanoTime = new AtomicLong();
    Duration delay = Duration.ofSeconds(5);
    CircuitBreaker<Object> breaker = CircuitBreaker.builder()
      .withFailureRateThreshold(50, 2, Duration.ofSeconds(30))
      .withSuccessThreshold(2)
      .withDelay(delay)
      .withTimeSource(nanoTime::get)
      .build();

    breaker.recordFailure();
    breaker.recordSuccess();
    assertTrue(breaker.isOpen());

    nanoTime.addAndGet(delay.toNanos());
    assertTrue(breaker.tryAcquirePermit());
    assertTrue(breaker.isHalfOpen());
    nanoTime.addAndGet(Duration.ofSeconds(1).toNanos());
    breaker.recordFailure();
    assertTrue(breaker.isOpen());
    assertEquals(breaker.getRemainingDelay(), delay);

    nanoTime.addAndGet(delay.toNanos() - 1);
    assertFalse(breaker.tryAcquirePermit());
    assertEquals(breaker.getRemainingDelay(), Duration.ofNanos(1));
    nanoTime.incrementAndGet();
    assertTrue(breaker.tryAcquirePermit());
    breaker.recordSuccess();
    assertTrue(breaker.isHalfOpen());
    assertTrue(breaker.tryAcquirePermit());
    breaker.recordSuccess();
    assertTrue(breaker.isClosed());
    assertEquals(breaker.getExecutionCount(), 0);

    // A result recorded as the breaker closed is still in the new window 29 seconds later.
    breaker.recordFailure();
    assertTrue(breaker.isClosed());
    nanoTime.addAndGet(Duration.ofSeconds(29).toNanos());
    breaker.recordSuccess();
    assertEquals(breaker.getExecutionCount(), 2);
    assertEquals(breaker.getFailureRate(), 50);
    assertTrue(breaker.isOpen());
  }

  public void shouldGetSuccessAndFailureStats() {
    // Given
    CircuitBreaker<Object> breaker = CircuitBreaker.builder()
      .withFailureThreshold(5, 10)
      .withSuccessThreshold(15, 20)
      .build();

    // When
    for (int i = 0; i < 7; i++)
      if (i % 2 == 0)
        breaker.recordSuccess();
      else
        breaker.recordFailure();

    // Then
    assertEquals(breaker.getFailureCount(), 3);
    assertEquals(breaker.getFailureRate(), 43);
    assertEquals(breaker.getSuccessCount(), 4);
    assertEquals(breaker.getSuccessRate(), 57);

    // When
    for (int i = 0; i < 15; i++)
      if (i % 4 == 0)
        breaker.recordFailure();
      else
        breaker.recordSuccess();

    // Then
    assertEquals(breaker.getFailureCount(), 2);
    assertEquals(breaker.getFailureRate(), 20);
    assertEquals(breaker.getSuccessCount(), 8);
    assertEquals(breaker.getSuccessRate(), 80);

    // When
    breaker.halfOpen();
    for (int i = 0; i < 15; i++)
      if (i % 3 == 0)
        breaker.recordFailure();
      else
        breaker.recordSuccess();

    // Then
    assertEquals(breaker.getFailureCount(), 5);
    assertEquals(breaker.getFailureRate(), 33);
    assertEquals(breaker.getSuccessCount(), 10);
    assertEquals(breaker.getSuccessRate(), 67);
  }
}
