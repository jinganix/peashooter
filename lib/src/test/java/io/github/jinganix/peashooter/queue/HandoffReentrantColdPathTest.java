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
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Re-entrant (cold) handoff paths: a nested submit/transfer issued on the same thread while an
 * outer transfer still holds the resident hot box must allocate a single-use cold box instead of
 * corrupting the outer handshake. The nested call happens inside the outer executor's {@code
 * execute} — the only window where the hot box is {@code inUse} on this thread (submit detaches
 * before executing, transfer does not).
 */
@DisplayName("Handoff reentrant cold path")
class HandoffReentrantColdPathTest {

  @Test
  @DisplayName("should run a nested submit inline on the cold path during an outer transfer")
  void shouldRunNestedSubmitInlineOnColdPathDuringOuterTransfer() {
    // Given an outer transfer whose executor submits nested work before running the command
    Thread caller = Thread.currentThread();
    AtomicBoolean nestedDrainRan = new AtomicBoolean();
    AtomicBoolean outerDrainRan = new AtomicBoolean();
    Executor reentrant =
        cmd -> {
          HandoffTemplate.submit(
              Runnable::run,
              caller,
              () -> nestedDrainRan.set(true),
              e -> {
                throw new AssertionError("nested submit must not be rejected", e);
              });
          cmd.run();
        };

    // When the outer transfer runs
    HandoffTemplate.Result outer =
        HandoffTemplate.transfer(
            reentrant,
            caller,
            () -> outerDrainRan.set(true),
            e -> {
              throw new AssertionError("outer transfer must not be rejected", e);
            });

    // Then the nested drain ran through the executor and the outer box still trampolines
    assertThat(nestedDrainRan).isTrue();
    assertThat(outer).isEqualTo(HandoffTemplate.Result.SYNC_LOOP);
    assertThat(outerDrainRan).isFalse();
  }

  @Test
  @DisplayName("should fail a nested submit fast on the cold path when its executor rejects")
  void shouldFailNestedSubmitFastOnColdPathWhenExecutorRejects() {
    // Given a nested submit whose executor rejects before starting the runner; prod onReject
    // never returns normally (it rethrows the scheduling failure), mirrored here with a sentinel
    Thread caller = Thread.currentThread();
    RejectedExecutionException rejection = new RejectedExecutionException("rejected");
    AtomicReference<Throwable> rejectedCause = new AtomicReference<>();
    AtomicBoolean nestedDrainRan = new AtomicBoolean();
    Executor rejecting =
        cmd -> {
          throw rejection;
        };
    Executor reentrant =
        cmd -> {
          assertThatThrownBy(() ->
                  HandoffTemplate.submit(
                      rejecting,
                      caller,
                      () -> nestedDrainRan.set(true),
                      e -> {
                        rejectedCause.set(e);
                        throw new IllegalStateException("sentinel", e);
                      }))
              .isInstanceOf(IllegalStateException.class);
          cmd.run();
        };

    // When the outer transfer runs its executor
    HandoffTemplate.Result outer =
        HandoffTemplate.transfer(
            reentrant,
            caller,
            () -> {},
            e -> {
              throw new AssertionError("outer transfer must not be rejected", e);
            });

    // Then only the nested submission observed the rejection, once, with the original cause
    assertThat(rejectedCause.get()).isSameAs(rejection);
    assertThat(nestedDrainRan).isFalse();
    assertThat(outer).isEqualTo(HandoffTemplate.Result.SYNC_LOOP);
  }

  @Test
  @DisplayName(
      "should keep a nested submit accepted on the cold path when its executor threw after starting")
  void shouldKeepNestedSubmitAcceptedOnColdPathWhenExecutorThrewAfterStarting() throws Exception {
    // Given a nested submit whose executor starts the runner on another thread and only then
    // throws: the started runner owns the drain, so the submission must not be rejected
    Thread caller = Thread.currentThread();
    AtomicBoolean nestedDrainRan = new AtomicBoolean();
    AtomicBoolean rejectionNotified = new AtomicBoolean();
    Executor startThenThrow =
        cmd -> {
          HandoffBoxes.HandoffBox box = (HandoffBoxes.HandoffBox) cmd;
          Thread runner = new Thread(cmd, "cold-submit-runner");
          runner.setDaemon(true);
          runner.start();
          long deadline = System.nanoTime() + 5_000_000_000L;
          while (box.runnerThread.get() == null && System.nanoTime() < deadline) {
            Thread.onSpinWait();
          }
          throw new IllegalStateException("threw after start");
        };
    Executor reentrant =
        cmd -> {
          HandoffTemplate.submit(
              startThenThrow,
              caller,
              () -> nestedDrainRan.set(true),
              e -> rejectionNotified.set(true));
          cmd.run();
        };

    // When the outer transfer runs
    HandoffTemplate.Result outer =
        HandoffTemplate.transfer(
            reentrant,
            caller,
            () -> {},
            e -> {
              throw new AssertionError("outer transfer must not be rejected", e);
            });

    // Then the nested drain ran on its own thread and nothing was rejected
    await().atMost(Duration.ofSeconds(5)).untilTrue(nestedDrainRan);
    assertThat(rejectionNotified).isFalse();
    assertThat(outer).isEqualTo(HandoffTemplate.Result.SYNC_LOOP);
  }

  @Test
  @DisplayName("should trampoline a nested transfer on the cold path when its executor runs inline")
  void shouldTrampolineNestedTransferOnColdPathWhenExecutorRunsInline() {
    // Given a nested transfer issued while the outer transfer holds the hot box
    Thread caller = Thread.currentThread();
    AtomicBoolean nestedDrainRan = new AtomicBoolean();
    AtomicBoolean nestedRejected = new AtomicBoolean();
    AtomicReference<HandoffTemplate.Result> nestedResult = new AtomicReference<>();
    Executor reentrant =
        cmd -> {
          nestedResult.set(
              HandoffTemplate.transfer(
                  Runnable::run,
                  caller,
                  () -> nestedDrainRan.set(true),
                  e -> nestedRejected.set(true)));
          cmd.run();
        };

    // When the outer transfer runs
    HandoffTemplate.Result outer =
        HandoffTemplate.transfer(
            reentrant,
            caller,
            () -> {},
            e -> {
              throw new AssertionError("outer transfer must not be rejected", e);
            });

    // Then the nested transfer trampolines without running its drain or rejecting
    assertThat(nestedResult.get()).isEqualTo(HandoffTemplate.Result.SYNC_LOOP);
    assertThat(nestedDrainRan).isFalse();
    assertThat(nestedRejected).isFalse();
    assertThat(outer).isEqualTo(HandoffTemplate.Result.SYNC_LOOP);
  }

  @Test
  @DisplayName("should reject only the head on the cold transfer path when its executor rejects")
  void shouldRejectOnlyHeadOnColdTransferPathWhenExecutorRejects() {
    // Given a nested transfer whose executor rejects before starting the runner
    Thread caller = Thread.currentThread();
    RejectedExecutionException rejection = new RejectedExecutionException("rejected");
    AtomicReference<Throwable> rejectedCause = new AtomicReference<>();
    AtomicBoolean nestedDrainRan = new AtomicBoolean();
    AtomicReference<HandoffTemplate.Result> nestedResult = new AtomicReference<>();
    Executor reentrant =
        cmd -> {
          nestedResult.set(
              HandoffTemplate.transfer(
                  c -> {
                    throw rejection;
                  },
                  caller,
                  () -> nestedDrainRan.set(true),
                  rejectedCause::set));
          cmd.run();
        };

    // When the outer transfer runs
    HandoffTemplate.Result outer =
        HandoffTemplate.transfer(
            reentrant,
            caller,
            () -> {},
            e -> {
              throw new AssertionError("outer transfer must not be rejected", e);
            });

    // Then the nested head was rejected once with the original cause and the outer still loops
    assertThat(nestedResult.get()).isEqualTo(HandoffTemplate.Result.REJECT_LOOP);
    assertThat(rejectedCause.get()).isSameAs(rejection);
    assertThat(nestedDrainRan).isFalse();
    assertThat(outer).isEqualTo(HandoffTemplate.Result.SYNC_LOOP);
  }

  @Test
  @DisplayName(
      "should propagate an inline throw from a nested submit on the cold path without rejecting")
  void shouldPropagateInlineThrowFromNestedSubmitOnColdPathWithoutRejecting() {
    // Given a nested submit whose executor runs the drain inline and then throws: the inline
    // failure must propagate as-is, never as a scheduling rejection of the nested submission
    Thread caller = Thread.currentThread();
    IllegalStateException boom = new IllegalStateException("inline boom");
    AtomicBoolean nestedDrainRan = new AtomicBoolean();
    AtomicBoolean rejectionNotified = new AtomicBoolean();
    Executor reentrant =
        cmd -> {
          assertThatThrownBy(() ->
                  HandoffTemplate.submit(
                      c -> {
                        c.run();
                        throw boom;
                      },
                      caller,
                      () -> nestedDrainRan.set(true),
                      e -> rejectionNotified.set(true)))
              .isSameAs(boom);
          cmd.run();
        };

    // When the outer transfer runs
    HandoffTemplate.Result outer =
        HandoffTemplate.transfer(
            reentrant,
            caller,
            () -> {},
            e -> {
              throw new AssertionError("outer transfer must not be rejected", e);
            });

    // Then the drain ran inline, the throw propagated untouched, and the outer still loops
    assertThat(nestedDrainRan).isTrue();
    assertThat(rejectionNotified).isFalse();
    assertThat(outer).isEqualTo(HandoffTemplate.Result.SYNC_LOOP);
  }

  @Test
  @DisplayName(
      "should propagate an inline throw from a nested transfer on the cold path without rejecting")
  void shouldPropagateInlineThrowFromNestedTransferOnColdPathWithoutRejecting() {
    // Given a nested transfer whose executor runs the command inline and then throws
    Thread caller = Thread.currentThread();
    IllegalStateException boom = new IllegalStateException("inline boom");
    AtomicBoolean nestedDrainRan = new AtomicBoolean();
    AtomicBoolean nestedRejected = new AtomicBoolean();
    Executor reentrant =
        cmd -> {
          assertThatThrownBy(() ->
                  HandoffTemplate.transfer(
                      c -> {
                        c.run();
                        throw boom;
                      },
                      caller,
                      () -> nestedDrainRan.set(true),
                      e -> nestedRejected.set(true)))
              .isSameAs(boom);
          cmd.run();
        };

    // When the outer transfer runs
    HandoffTemplate.Result outer =
        HandoffTemplate.transfer(
            reentrant,
            caller,
            () -> {},
            e -> {
              throw new AssertionError("outer transfer must not be rejected", e);
            });

    // Then the throw propagated untouched (no rejection) and the outer transfer still loops
    assertThat(nestedDrainRan).isFalse();
    assertThat(nestedRejected).isFalse();
    assertThat(outer).isEqualTo(HandoffTemplate.Result.SYNC_LOOP);
  }

  @Test
  @DisplayName(
      "should keep a nested transfer async on the cold path when its executor threw after starting")
  void shouldKeepNestedTransferAsyncOnColdPathWhenExecutorThrewAfterStarting() {
    // Given a nested transfer whose executor starts the runner on another thread and then throws
    Thread caller = Thread.currentThread();
    AtomicBoolean nestedDrainRan = new AtomicBoolean();
    AtomicBoolean nestedRejected = new AtomicBoolean();
    AtomicReference<HandoffTemplate.Result> nestedResult = new AtomicReference<>();
    Executor startThenThrow =
        cmd -> {
          HandoffBoxes.HandoffBox box = (HandoffBoxes.HandoffBox) cmd;
          Thread runner = new Thread(cmd, "cold-transfer-runner");
          runner.setDaemon(true);
          runner.start();
          long deadline = System.nanoTime() + 5_000_000_000L;
          while (box.runnerThread.get() == null && System.nanoTime() < deadline) {
            Thread.onSpinWait();
          }
          throw new IllegalStateException("threw after start");
        };
    Executor reentrant =
        cmd -> {
          nestedResult.set(
              HandoffTemplate.transfer(
                  startThenThrow,
                  caller,
                  () -> nestedDrainRan.set(true),
                  e -> nestedRejected.set(true)));
          cmd.run();
        };

    // When the outer transfer runs
    HandoffTemplate.Result outer =
        HandoffTemplate.transfer(
            reentrant,
            caller,
            () -> {},
            e -> {
              throw new AssertionError("outer transfer must not be rejected", e);
            });

    // Then the nested runner owns its drain: async result, no rejection, drain ran
    assertThat(nestedResult.get()).isEqualTo(HandoffTemplate.Result.ASYNC_RETURN);
    assertThat(nestedRejected).isFalse();
    await().atMost(Duration.ofSeconds(5)).untilTrue(nestedDrainRan);
    assertThat(outer).isEqualTo(HandoffTemplate.Result.SYNC_LOOP);
  }
}
