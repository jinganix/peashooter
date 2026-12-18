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
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Failure handling when resuming a preserved backlog whose heads' executors reject. */
@DisplayName("TaskQueue preserved backlog resume")
class TaskQueuePreservedBacklogResumeTest {

  static final class RejectCapture implements Runnable, RejectionAware {
    final Runnable delegate;
    final AtomicReference<Throwable> rejected = new AtomicReference<>();
    final AtomicInteger runs = new AtomicInteger();

    RejectCapture(Runnable delegate) {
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

  private static Runnable interruptTrigger() {
    return () -> {
      throw new CompletionException(new InterruptedException("boom"));
    };
  }

  @Test
  @DisplayName("should discard only the rejecting preserved head and resume the next one")
  void shouldDiscardOnlyRejectingPreservedHeadAndResumeNextOne() {
    TaskQueue queue = new TaskQueue();
    List<Runnable> captured = new ArrayList<>();
    Executor capturing = captured::add;
    RejectedExecutionException headRejection = new RejectedExecutionException("head saturated");
    Executor rejectingHead =
        command -> {
          throw headRejection;
        };
    RejectCapture first = new RejectCapture(() -> {});
    RejectCapture second = new RejectCapture(() -> {});
    RejectedExecutionException triggerRejection =
        new RejectedExecutionException("trigger saturated");
    Executor rejectingTrigger =
        command -> {
          throw triggerRejection;
        };
    RejectCapture trigger = new RejectCapture(() -> {});

    // Given a claimed runner with a backlog that an interrupted batch leaves queued
    queue.execute(capturing, interruptTrigger());
    queue.execute(rejectingHead, first);
    queue.execute(capturing, second);
    captured.remove(0).run();
    assertThat(Thread.interrupted()).isTrue();

    // When the next submission is rejected at the tail Then resuming tries the preserved head
    assertThatThrownBy(() -> queue.execute(rejectingTrigger, trigger)).isSameAs(triggerRejection);

    // Then only the rejected submissions are notified and the surviving head stays queued
    assertThat(trigger.rejected.get()).isSameAs(triggerRejection);
    assertThat(first.rejected.get()).isSameAs(headRejection);
    assertThat(second.rejected.get()).isNull();
    assertThat(first.runs.get()).isZero();
    assertThat(queue.size()).isEqualTo(1);
    assertThat(captured).hasSize(1);

    // And the resumed runner drains the surviving head
    captured.remove(0).run();
    assertThat(second.runs.get()).isEqualTo(1);
    assertThat(second.rejected.get()).isNull();
    assertThat(queue.isIdle()).isTrue();
  }

  @Test
  @DisplayName("should stop and release the claim when every preserved head is rejected")
  void shouldStopAndReleaseClaimWhenEveryPreservedHeadIsRejected() {
    TaskQueue queue = new TaskQueue();
    List<Runnable> captured = new ArrayList<>();
    Executor capturing = captured::add;
    RejectedExecutionException headRejection = new RejectedExecutionException("head saturated");
    Executor rejectingHead =
        command -> {
          throw headRejection;
        };
    RejectCapture first = new RejectCapture(() -> {});
    RejectedExecutionException triggerRejection =
        new RejectedExecutionException("trigger saturated");
    Executor rejectingTrigger =
        command -> {
          throw triggerRejection;
        };
    RejectCapture trigger = new RejectCapture(() -> {});

    // Given a claimed runner with one backlog task whose executor rejects on resume
    queue.execute(capturing, interruptTrigger());
    queue.execute(rejectingHead, first);
    captured.remove(0).run();
    assertThat(Thread.interrupted()).isTrue();

    // When the tail trigger is rejected Then the only preserved head is rejected too
    assertThatThrownBy(() -> queue.execute(rejectingTrigger, trigger)).isSameAs(triggerRejection);

    // Then the queue is empty and usable instead of stranding a dead claim
    assertThat(trigger.rejected.get()).isSameAs(triggerRejection);
    assertThat(first.rejected.get()).isSameAs(headRejection);
    assertThat(first.runs.get()).isZero();
    assertThat(queue.size()).isZero();
    assertThat(queue.isIdle()).isTrue();

    CountDownLatch latch = new CountDownLatch(1);
    queue.execute(Runnable::run, latch::countDown);
    assertThat(latch.getCount()).isZero();
  }

  @Test
  @DisplayName("should contain a resume failure when the started runner keeps draining")
  void shouldContainResumeFailureWhenStartedRunnerKeepsDraining() throws Exception {
    TaskQueue queue = new TaskQueue();
    List<Runnable> captured = new ArrayList<>();
    Executor capturing = captured::add;
    CountDownLatch firstRan = new CountDownLatch(1);
    CountDownLatch secondRan = new CountDownLatch(1);
    RejectCapture first = new RejectCapture(firstRan::countDown);
    RejectCapture second = new RejectCapture(secondRan::countDown);
    RejectedExecutionException resumeThrown = new RejectedExecutionException("threw after start");
    Thread[] resumeRunner = new Thread[1];
    Executor startThenThrow =
        command -> {
          Thread thread = new Thread(command, "resume-start-then-throw");
          thread.setDaemon(true);
          thread.start();
          resumeRunner[0] = thread;
          try {
            assertThat(firstRan.await(5, TimeUnit.SECONDS)).isTrue();
          } catch (InterruptedException e) {
            throw new AssertionError(e);
          }
          throw resumeThrown;
        };
    RejectedExecutionException triggerRejection =
        new RejectedExecutionException("trigger saturated");
    Executor rejectingTrigger =
        command -> {
          throw triggerRejection;
        };
    RejectCapture trigger = new RejectCapture(() -> {});

    // Given a claimed runner with a backlog whose head's executor starts and then throws
    queue.execute(capturing, interruptTrigger());
    queue.execute(startThenThrow, first);
    queue.execute(startThenThrow, second);
    captured.remove(0).run();
    assertThat(Thread.interrupted()).isTrue();

    // When the tail trigger is rejected Then the started runner owns the drain
    assertThatThrownBy(() -> queue.execute(rejectingTrigger, trigger)).isSameAs(triggerRejection);
    resumeRunner[0].join(5_000);
    assertThat(secondRan.await(5, TimeUnit.SECONDS)).isTrue();

    // Then tasks that already ran are never rejected and the trigger failure still surfaces
    assertThat(first.runs.get()).isEqualTo(1);
    assertThat(second.runs.get()).isEqualTo(1);
    assertThat(first.rejected.get()).isNull();
    assertThat(second.rejected.get()).isNull();
    assertThat(trigger.rejected.get()).isSameAs(triggerRejection);
    await().atMost(Duration.ofSeconds(5)).until(queue::isIdle);
  }

  @Test
  @DisplayName("should propagate a resume Error when the executor throws after starting the runner")
  void shouldPropagateResumeErrorWhenExecutorThrowsAfterStartingRunner() throws Exception {
    TaskQueue queue = new TaskQueue();
    List<Runnable> captured = new ArrayList<>();
    Executor capturing = captured::add;
    CountDownLatch firstRan = new CountDownLatch(1);
    AssertionError fatal = new AssertionError("resume boom");
    Thread[] resumeRunner = new Thread[1];
    Executor startThenThrowError =
        command -> {
          Thread thread = new Thread(command, "resume-error-runner");
          thread.setDaemon(true);
          thread.start();
          resumeRunner[0] = thread;
          try {
            assertThat(firstRan.await(5, TimeUnit.SECONDS)).isTrue();
          } catch (InterruptedException e) {
            throw new AssertionError(e);
          }
          throw fatal;
        };
    RejectCapture first = new RejectCapture(firstRan::countDown);
    RejectCapture second = new RejectCapture(() -> {});
    RejectedExecutionException triggerRejection =
        new RejectedExecutionException("trigger saturated");
    Executor rejectingTrigger =
        command -> {
          throw triggerRejection;
        };
    RejectCapture trigger = new RejectCapture(() -> {});

    // Given a claimed runner with a backlog whose head's executor starts and then throws an Error
    queue.execute(capturing, interruptTrigger());
    queue.execute(startThenThrowError, first);
    queue.execute(startThenThrowError, second);
    captured.remove(0).run();
    assertThat(Thread.interrupted()).isTrue();

    // When the tail trigger is rejected Then resuming throws the Error after its runner started
    assertThatThrownBy(() -> queue.execute(rejectingTrigger, trigger)).isSameAs(fatal);
    resumeRunner[0].join(5_000);

    // Then the Error stays loud, the body that ran is never rejected, and the backlog finished
    assertThat(first.runs.get()).isEqualTo(1);
    assertThat(first.rejected.get()).isNull();
    assertThat(second.runs.get()).isEqualTo(1);
    assertThat(second.rejected.get()).isNull();
    assertThat(trigger.rejected.get()).isSameAs(triggerRejection);
    await().atMost(Duration.ofSeconds(5)).until(queue::isIdle);
  }

  @Test
  @DisplayName("should propagate an Error and keep the whole backlog when a preserved head throws")
  void shouldPropagateErrorAndKeepWholeBacklogWhenPreservedHeadThrows() {
    TaskQueue queue = new TaskQueue();
    List<Runnable> captured = new ArrayList<>();
    Executor capturing = captured::add;
    AssertionError fatal = new AssertionError("executor boom");
    AtomicBoolean failOnce = new AtomicBoolean(true);
    Executor errorOnce =
        command -> {
          if (failOnce.getAndSet(false)) {
            throw fatal;
          }
          command.run();
        };
    List<String> order = new ArrayList<>();
    RejectCapture first = new RejectCapture(() -> order.add("first"));
    RejectCapture second = new RejectCapture(() -> order.add("second"));
    RejectCapture trigger = new RejectCapture(() -> order.add("trigger"));
    RejectedExecutionException triggerRejection =
        new RejectedExecutionException("trigger saturated");
    Executor rejectingTrigger =
        command -> {
          throw triggerRejection;
        };

    // Given a claimed runner with a preserved backlog whose head executor throws an Error
    queue.execute(capturing, interruptTrigger());
    queue.execute(errorOnce, first);
    queue.execute(capturing, second);
    captured.remove(0).run();
    assertThat(Thread.interrupted()).isTrue();

    // When the next submit is rejected and the preserved head is resumed on that executor
    assertThatThrownBy(() -> queue.execute(rejectingTrigger, trigger)).isSameAs(fatal);

    // Then the Error stays loud, no backlog task is discarded, and the claim is released
    assertThat(trigger.rejected.get()).isSameAs(triggerRejection);
    assertThat(first.rejected.get()).isNull();
    assertThat(second.rejected.get()).isNull();
    assertThat(first.runs.get()).isZero();
    assertThat(second.runs.get()).isZero();
    assertThat(queue.size()).isEqualTo(2);
    assertThat(captured).isEmpty();

    // And the next submit resumes the preserved backlog in order
    RejectCapture third = new RejectCapture(() -> order.add("third"));
    queue.execute(Runnable::run, third);
    while (!captured.isEmpty()) {
      captured.remove(0).run();
    }
    assertThat(first.runs.get()).isEqualTo(1);
    assertThat(second.runs.get()).isEqualTo(1);
    assertThat(third.runs.get()).isEqualTo(1);
    assertThat(order).containsExactly("first", "second", "third");
    assertThat(queue.isIdle()).isTrue();
  }
}
