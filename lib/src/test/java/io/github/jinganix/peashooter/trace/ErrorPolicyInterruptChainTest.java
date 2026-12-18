/*
 * Copyright (c) 2020 The Peashooter Authors, All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 * https://github.com/jinganix/peashooter
 */

package io.github.jinganix.peashooter.trace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("ErrorPolicy interrupt chain")
class ErrorPolicyInterruptChainTest {

  @AfterEach
  void clearInterrupt() {
    Thread.interrupted();
  }

  @Test
  @DisplayName("should restore the interrupt when the failure is wrapped in a completion exception")
  void shouldRestoreInterruptWhenFailureWrappedInCompletionException() {
    Thread.interrupted();
    CompletionException wrapped = new CompletionException(new InterruptedException("stop"));
    assertThatThrownBy(() -> ErrorPolicy.UNCHECKED.rethrowUnchecked(wrapped)).isSameAs(wrapped);
    assertThat(Thread.currentThread().isInterrupted()).isTrue();
  }

  @Test
  @DisplayName(
      "should restore the interrupt when the delegate failure is wrapped in an execution exception")
  void shouldRestoreInterruptWhenDelegateFailureWrappedInExecutionException() throws Exception {
    Thread.interrupted();
    ExecutionException wrapped = new ExecutionException(new InterruptedException("stop"));
    try {
      ErrorPolicy.CALLABLE.rethrowDelegate(wrapped, null);
    } catch (ExecutionException e) {
      assertThat(e).isSameAs(wrapped);
    }
    assertThat(Thread.currentThread().isInterrupted()).isTrue();
  }

  @Test
  @DisplayName("should map checked failures consistently across every policy")
  void shouldMapCheckedFailuresConsistentlyAcrossEveryPolicy() throws Exception {
    java.io.IOException pending = new java.io.IOException("pending");
    // TYPED with the witness matching propagates the same instance unwrapped.
    assertThatThrownBy(() -> ErrorPolicy.TYPED.rethrowDelegate(pending, java.io.IOException.class))
        .isSameAs(pending);
    // CALLABLE propagates any checked Exception unwrapped.
    assertThatThrownBy(() -> ErrorPolicy.CALLABLE.rethrowDelegate(pending, null)).isSameAs(pending);
    // UNCHECKED wraps the checked failure in a CompletionException carrying it as cause.
    assertThatThrownBy(() -> ErrorPolicy.UNCHECKED.rethrowDelegate(pending, null))
        .isInstanceOfSatisfying(
            CompletionException.class, thrown -> assertThat(thrown.getCause()).isSameAs(pending));
    // Interrupt-carrying failures restore the interrupt flag.
    Thread.interrupted();
    CompletionException wrapped = new CompletionException(new InterruptedException("stop"));
    assertThatThrownBy(() -> ErrorPolicy.TYPED.rethrowDelegate(wrapped, null)).isSameAs(wrapped);
    assertThat(Thread.currentThread().isInterrupted()).isTrue();
  }

  @Test
  @DisplayName("should not restore an interrupt when the failure is ordinary")
  void shouldNotRestoreInterruptWhenFailureIsOrdinary() {
    Thread.interrupted();
    IllegalStateException failure = new IllegalStateException("boom");
    assertThatThrownBy(() -> ErrorPolicy.UNCHECKED.rethrowUnchecked(failure)).isSameAs(failure);
    assertThat(Thread.currentThread().isInterrupted()).isFalse();
  }
}
