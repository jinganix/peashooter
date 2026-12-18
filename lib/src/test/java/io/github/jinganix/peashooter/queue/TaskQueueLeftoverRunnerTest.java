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

package io.github.jinganix.peashooter.queue;

import static io.github.jinganix.peashooter.utils.TestUtils.uncheckedRun;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * An executor that dispatches the handoff command to a worker and then throws, before that worker
 * starts, must not leave a live drainer behind a rejected submission.
 */
@DisplayName("TaskQueue leftover runner")
class TaskQueueLeftoverRunnerTest {

  static final class Capture implements Runnable, RejectionAware {
    final Runnable delegate;
    final AtomicReference<Throwable> rejected = new AtomicReference<>();
    final AtomicInteger runs = new AtomicInteger();

    Capture(Runnable delegate) {
      this.delegate = delegate;
    }

    @Override
    public void run() {
      runs.incrementAndGet();
      delegate.run();
    }

    @Override
    public void rejected(Throwable cause) {
      rejected.set(cause);
    }
  }

  /** Executor that starts a gated worker on the command, then throws before the worker runs it. */
  private static Executor dispatchToGatedWorkerThenThrow(
      CountDownLatch gate, CountDownLatch done, RuntimeException failure) {
    return command -> {
      Thread worker =
          new Thread(
              () -> {
                uncheckedRun(gate::await);
                try {
                  command.run();
                } finally {
                  done.countDown();
                }
              },
              "dispatch-then-throw-worker");
      worker.setDaemon(true);
      worker.start();
      throw failure;
    };
  }

  @Test
  @DisplayName(
      "should not drain a later submit when a dispatched submit command runs after the throw")
  void shouldNotDrainLaterSubmitWhenDispatchedSubmitCommandRunsAfterThrow() throws Exception {
    // Given a submit whose executor dispatches the command to a gated worker and then throws
    TaskQueue queue = new TaskQueue();
    RejectedExecutionException rejection = new RejectedExecutionException("threw after dispatch");
    CountDownLatch workerGate = new CountDownLatch(1);
    CountDownLatch workerDone = new CountDownLatch(1);
    Executor dispatchThenThrow = dispatchToGatedWorkerThenThrow(workerGate, workerDone, rejection);
    AtomicInteger firstRuns = new AtomicInteger();
    AtomicInteger secondRuns = new AtomicInteger();

    assertThatThrownBy(() -> queue.execute(dispatchThenThrow, firstRuns::incrementAndGet))
        .isSameAs(rejection);
    List<Runnable> captured = new ArrayList<>();
    queue.execute(captured::add, secondRuns::incrementAndGet);
    assertThat(captured).hasSize(1);

    // When the leftover worker from the rejected submit runs the command it was handed
    workerGate.countDown();
    assertThat(workerDone.await(5, TimeUnit.SECONDS)).isTrue();

    // Then the later submission's drain is untouched: only its own captured runner runs it
    assertThat(firstRuns).hasValue(0);
    assertThat(secondRuns).hasValue(0);
    captured.remove(0).run();
    assertThat(secondRuns).hasValue(1);
    assertThat(queue.isIdle()).isTrue();
  }

  @Test
  @DisplayName(
      "should not run a resumed backlog when a dispatched resumption worker runs after the throw")
  void shouldNotRunResumedBacklogWhenDispatchedResumptionWorkerRunsAfterThrow() throws Exception {
    // Given a preserved backlog [first on the dispatching executor, second on a capturing one]
    TaskQueue queue = new TaskQueue();
    List<Runnable> captured = new ArrayList<>();
    RejectedExecutionException dispatchThrow =
        new RejectedExecutionException("resume dispatch threw");
    CountDownLatch workerGate = new CountDownLatch(1);
    CountDownLatch workerDone = new CountDownLatch(1);
    Executor dispatchThenThrow =
        dispatchToGatedWorkerThenThrow(workerGate, workerDone, dispatchThrow);
    Capture first = new Capture(() -> {});
    Capture second = new Capture(() -> {});
    queue.execute(
        captured::add,
        () -> {
          throw new CompletionException(new InterruptedException("boom"));
        });
    queue.execute(dispatchThenThrow, first);
    queue.execute(captured::add, second);
    captured.remove(0).run();
    assertThat(Thread.interrupted()).isTrue();

    // When the next submit is rejected and the preserved head is resumed on the dispatching
    // executor
    RejectedExecutionException triggerRejection =
        new RejectedExecutionException("trigger saturated");
    Executor rejectingTrigger =
        command -> {
          throw triggerRejection;
        };
    Capture trigger = new Capture(() -> {});
    assertThatThrownBy(() -> queue.execute(rejectingTrigger, trigger)).isSameAs(triggerRejection);
    assertThat(first.rejected.get()).isSameAs(dispatchThrow);
    assertThat(trigger.rejected.get()).isSameAs(triggerRejection);
    assertThat(second.rejected.get()).isNull();
    assertThat(captured).hasSize(1);

    // Then the leftover worker from the dispatched resumption does not drain the backlog
    workerGate.countDown();
    assertThat(workerDone.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(first.runs).hasValue(0);
    assertThat(second.runs).hasValue(0);

    // And the captured resumption runner resumes the surviving head
    captured.remove(0).run();
    assertThat(second.runs).hasValue(1);
    assertThat(queue.isIdle()).isTrue();
  }
}
