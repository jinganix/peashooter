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

package io.github.jinganix.peashooter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.jinganix.peashooter.trace.Span;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("SpanScope close restore failure")
class SpanScopeRestoreFailureRetryTest {

  @Test
  @DisplayName("should not consume the scope when restoring the previous span fails")
  void shouldNotConsumeScopeWhenRestoreFails() {
    Span previous = Span.ofIds("a".repeat(32), "b".repeat(16), null);
    Span installed = Span.ofIds("c".repeat(32), "d".repeat(16), null);
    AtomicReference<Span> current = new AtomicReference<>(previous);
    AtomicBoolean failNextRestore = new AtomicBoolean(true);
    SpanAccessor accessor =
        new SpanAccessor() {
          @Override
          public Span getSpan() {
            return current.get();
          }

          @Override
          public void setSpan(Span span) {
            if (span == previous && failNextRestore.compareAndSet(true, false)) {
              throw new IllegalStateException("restore boom");
            }
            current.set(span);
          }

          @Override
          public void clearSpan() {
            current.set(null);
          }
        };

    SpanAccessor.Scope scope = accessor.scope(installed);

    // When: the first close fails while restoring
    assertThatThrownBy(scope::close).isInstanceOf(IllegalStateException.class);
    // Then: the installed span is still present and a retry restores it
    assertThat(current.get()).isSameAs(installed);
    scope.close();
    assertThat(current.get()).isSameAs(previous);
  }
}
