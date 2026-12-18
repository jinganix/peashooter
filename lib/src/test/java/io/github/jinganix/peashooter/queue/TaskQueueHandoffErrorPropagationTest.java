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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.jinganix.peashooter.ExecutionStats;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** A handoff executor that throws an Error after the handoff command ran must stay loud. */
@DisplayName("TaskQueue handoff error propagation")
class TaskQueueHandoffErrorPropagationTest {

  @Test
  @DisplayName("should propagate a handoff Error that follows inline execution")
  void shouldPropagateHandoffErrorThatFollowsInlineExecution() {
    TaskQueue queue = new TaskQueue();
    List<Runnable> captured = new ArrayList<>();
    Executor capturing = captured::add;
    AssertionError fatal = new AssertionError("handoff boom");
    AtomicBoolean throwOnce = new AtomicBoolean(true);
    Executor inlineThenThrowOnce =
        command -> {
          command.run();
          if (throwOnce.getAndSet(false)) {
            throw fatal;
          }
        };
    CountDownLatch firstRan = new CountDownLatch(1);
    AtomicBoolean secondRan = new AtomicBoolean();
    queue.execute(capturing, firstRan::countDown);
    queue.execute(inlineThenThrowOnce, () -> secondRan.set(true));

    // When the captured runner hands off to an executor that runs the box inline then throws
    assertThatThrownBy(() -> captured.remove(0).run()).isSameAs(fatal);

    // Then the Error stays loud while the unrun head is preserved behind a released claim
    assertThat(firstRan.getCount()).isZero();
    assertThat(secondRan).isFalse();
    assertThat(queue.hasPending()).isTrue();

    // And the next submit resumes the preserved head and runs new work in order
    AtomicBoolean thirdRan = new AtomicBoolean();
    queue.execute(Runnable::run, () -> thirdRan.set(true));
    assertThat(secondRan).isTrue();
    assertThat(thirdRan).isTrue();
    assertThat(queue.isIdle()).isTrue();
  }

  @Test
  @DisplayName("should propagate a lockable handoff Error and release the external lock")
  void shouldPropagateLockableHandoffErrorAndReleaseExternalLock() {
    ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    try {
      AtomicInteger unlocks = new AtomicInteger();
      AtomicBoolean throwOnce = new AtomicBoolean(true);
      AssertionError fatal = new AssertionError("lockable handoff boom");
      LockableTaskQueue queue =
          new LockableTaskQueue(new ExecutionCountStats(), scheduler) {
            @Override
            protected boolean tryLock(ExecutionStats stats) {
              return true;
            }

            @Override
            protected boolean shouldYield(ExecutionStats stats) {
              return false;
            }

            @Override
            protected void unlock() {
              unlocks.incrementAndGet();
            }
          };
      List<Runnable> captured = new ArrayList<>();
      Executor capturing = captured::add;
      Executor inlineThenThrowOnce =
          command -> {
            command.run();
            if (throwOnce.getAndSet(false)) {
              throw fatal;
            }
          };
      AtomicBoolean firstRan = new AtomicBoolean();
      AtomicBoolean secondRan = new AtomicBoolean();
      queue.execute(capturing, () -> firstRan.set(true));
      queue.execute(inlineThenThrowOnce, () -> secondRan.set(true));

      // When the captured runner hands off and the executor throws an Error after the inline run
      assertThatThrownBy(() -> captured.remove(0).run()).isSameAs(fatal);

      // Then the Error stays loud, the lock is released once, and the backlog is preserved
      assertThat(firstRan).isTrue();
      assertThat(secondRan).isFalse();
      assertThat(unlocks).hasValue(1);
      assertThat(queue.hasPending()).isTrue();

      // And the next submit resumes the preserved head under a fresh lock hold
      AtomicBoolean thirdRan = new AtomicBoolean();
      queue.execute(Runnable::run, () -> thirdRan.set(true));
      assertThat(secondRan).isTrue();
      assertThat(thirdRan).isTrue();
      assertThat(unlocks).hasValue(2);
      assertThat(queue.isIdle()).isTrue();
    } finally {
      scheduler.shutdownNow();
    }
  }
}
