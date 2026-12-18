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
import io.github.jinganix.peashooter.trace.DefaultTracer;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Sync provider failure dispatch")
class SyncProviderFailureDispatchTest {

  static final class AwareSupplier implements Supplier<String>, RejectionAware {
    final AtomicReference<Throwable> seen = new AtomicReference<>();

    @Override
    public String get() {
      return "value";
    }

    @Override
    public void rejected(Throwable cause) {
      seen.set(cause);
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
          public io.github.jinganix.peashooter.queue.TaskQueue getForSubmit(String key) {
            throw failure;
          }

          @Override
          public void abortSubmit(
              String key, io.github.jinganix.peashooter.queue.TaskQueue queue) {}
        };
    Tracer tracer = new DefaultTracer();
    return new OrderedTraceExecutor(
        failing, new DefaultExecutorSelector(new TraceExecutor(Runnable::run, tracer)), tracer);
  }

  @Test
  @DisplayName("should notify an aware supplier when the queue provider fails a sync supply")
  void shouldNotifyAwareSupplierWhenQueueProviderFailsSyncSupply() {
    // Given a provider whose fence fails and a supplier that observes rejections
    IllegalStateException failure = new IllegalStateException("provider shut down");
    OrderedTraceExecutor executor = failingProviderExecutor(failure);
    AwareSupplier supplier = new AwareSupplier();

    // When the sync submission hits the provider failure Then the failure surfaces to the caller
    assertThatThrownBy(() -> executor.supply("k", supplier)).isSameAs(failure);

    // And the supplier observes the rejection, like the async submission paths
    assertThat(supplier.seen.get()).isSameAs(failure);
  }
}
