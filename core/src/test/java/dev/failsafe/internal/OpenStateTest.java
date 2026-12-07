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
import dev.failsafe.CircuitBreaker.State;
import org.testng.annotations.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import static org.testng.Assert.*;

@Test
public class OpenStateTest {
  public void shouldAllowPermitAtDelay() {
    // Given
    Duration delay = Duration.ofMillis(100);
    AtomicLong nanoTime = new AtomicLong(Long.MAX_VALUE);
    CircuitBreaker<Object> breaker = CircuitBreaker.builder()
      .withDelay(delay)
      .withTimeSource(nanoTime::get)
      .build();
    assertEquals(breaker.getRemainingDelay(), Duration.ZERO);
    breaker.open();
    assertEquals(breaker.getRemainingDelay(), delay);

    // Just before the delay expires, even after the nanosecond reading wraps
    nanoTime.addAndGet(delay.toNanos() - 1);
    assertEquals(breaker.getRemainingDelay(), Duration.ofNanos(1));
    assertFalse(breaker.tryAcquirePermit());
    assertEquals(breaker.getState(), State.OPEN);

    // Exactly at the delay boundary
    nanoTime.incrementAndGet();
    assertEquals(breaker.getRemainingDelay(), Duration.ZERO);
    assertEquals(breaker.getState(), State.OPEN);
    assertTrue(breaker.tryAcquirePermit());
    assertEquals(breaker.getState(), State.HALF_OPEN);
    assertEquals(breaker.getRemainingDelay(), Duration.ZERO);
  }

  public void shouldAllowPermitAfterDelay() {
    // Given
    Duration delay = Duration.ofMillis(10);
    AtomicLong nanoTime = new AtomicLong();
    CircuitBreaker<Object> breaker = CircuitBreaker.builder()
      .withDelay(delay)
      .withTimeSource(nanoTime::get)
      .build();
    breaker.open();

    // When
    nanoTime.addAndGet(delay.toNanos() + 1);

    // Then
    assertEquals(breaker.getRemainingDelay(), Duration.ZERO);
    assertTrue(breaker.tryAcquirePermit());
    assertEquals(breaker.getState(), State.HALF_OPEN);
  }
}
