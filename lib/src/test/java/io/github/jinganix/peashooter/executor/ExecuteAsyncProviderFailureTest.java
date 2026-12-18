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

package io.github.jinganix.peashooter.executor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.jinganix.peashooter.TaskQueueProvider;
import io.github.jinganix.peashooter.Tracer;
import io.github.jinganix.peashooter.queue.RejectionAware;
import io.github.jinganix.peashooter.queue.TaskQueue;
import io.github.jinganix.peashooter.trace.DefaultTracer;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Fire-and-forget provider failure dispatch")
class ExecuteAsyncProviderFailureTest {

  static final class AwareTask implements Runnable, RejectionAware {
    final AtomicReference<Throwable> seen = new AtomicReference<>();
    final boolean throwOnReject;

    AwareTask(boolean throwOnReject) {
      this.throwOnReject = throwOnReject;
    }

    @Override
    public void run() {}

    @Override
    public void rejected(Throwable cause) {
      seen.set(cause);
      if (throwOnReject) {
        throw new IllegalStateException("callback boom");
      }
    }
  }

  private static OrderedTraceExecutor failingProviderExecutor(IllegalStateException failure) {
    TaskQueueProvider failing =
        new TaskQueueProvider() {
          @Override
          public boolean isIdle(String key) {
            return true;
          }

          @Override
          public boolean hasPending(String key) {
            return false;
          }

          @Override
          public TaskQueue getForSubmit(String key) {
            throw failure;
          }

          @Override
          public void abortSubmit(String key, TaskQueue queue) {}
        };
    Tracer tracer = new DefaultTracer();
    return new OrderedTraceExecutor(
        failing, new DefaultExecutorSelector(new TraceExecutor(Runnable::run, tracer)), tracer);
  }

  @Test
  @DisplayName("should notify an aware task and rethrow when the provider fails a submit")
  void shouldNotifyAwareTaskAndRethrowWhenProviderFailsSubmit() {
    // Given a provider whose fence fails and a task that observes rejections
    IllegalStateException failure = new IllegalStateException("provider shut down");
    OrderedTraceExecutor executor = failingProviderExecutor(failure);
    AwareTask task = new AwareTask(false);

    // When the fire-and-forget submission hits the provider failure
    assertThatThrownBy(() -> executor.executeAsync("k", task)).isSameAs(failure);

    // Then the task observes the original failure and the caller observes it too
    assertThat(task.seen.get()).isSameAs(failure);
  }

  @Test
  @DisplayName("should contain a throwing rejection callback and keep the provider failure")
  void shouldContainThrowingRejectionCallbackAndKeepProviderFailure() {
    // Given a failing provider and a task whose rejection callback throws
    IllegalStateException failure = new IllegalStateException("provider shut down");
    OrderedTraceExecutor executor = failingProviderExecutor(failure);
    AwareTask task = new AwareTask(true);

    // When the callback throws while the rejection is dispatched
    assertThatThrownBy(() -> executor.executeAsync("k", task)).isSameAs(failure);

    // Then the provider failure still wins with the callback failure suppressed onto it
    assertThat(task.seen.get()).isSameAs(failure);
    assertThat(failure.getSuppressed())
        .anySatisfy(suppressed -> assertThat(suppressed).hasMessage("callback boom"));
  }
}
