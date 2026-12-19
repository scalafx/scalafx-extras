/*
 * Copyright (c) 2011-2026, ScalaFX Project
 * All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 *     * Redistributions of source code must retain the above copyright
 *       notice, this list of conditions and the following disclaimer.
 *     * Redistributions in binary form must reproduce the above copyright
 *       notice, this list of conditions and the following disclaimer in the
 *       documentation and/or other materials provided with the distribution.
 *     * Neither the name of the ScalaFX Project nor the
 *       names of its contributors may be used to endorse or promote products
 *       derived from this software without specific prior written permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
 * ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
 * WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED. IN NO EVENT SHALL THE SCALAFX PROJECT OR ITS CONTRIBUTORS BE LIABLE
 * FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
 * DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
 * SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED
 * AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
 * (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
 * SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */

package org.scalafx.extras

import org.scalafx.extras.BusyWorker.SimpleTask
import org.scalatest.Outcome
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scalafx.scene.Scene
import scalafx.scene.control.Button
import scalafx.scene.layout.StackPane
import scalafx.stage.Stage

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{CountDownLatch, Future, TimeUnit}
import scala.util.Try

class BusyWorkerSpec extends AnyFlatSpec with Matchers {

  // BusyWorker requires JavaFX toolkit, it may not be possible to start it in a headless environment
  private lazy val fxAvailable: Boolean = Try(initFX()).isSuccess

  override def withFixture(test: NoArgTest): Outcome = {
    assume(fxAvailable, "JavaFX toolkit cannot be initialized")
    super.withFixture(test)
  }

  /** Task that blocks until `release` is counted down, `started` is incremented when `call()` begins. */
  private class BlockingTask(release: CountDownLatch, started: AtomicInteger) extends SimpleTask[Int] {
    override def call(): Int = {
      started.incrementAndGet()
      release.await(10, TimeUnit.SECONDS)
      42
    }
  }

  /** Wait until `cond`, evaluated on FX thread, is `true`, so all pending FX updates were applied. */
  private def waitUntilOnFX(cond: => Boolean, timeoutMillis: Long = 5000): Boolean = {
    val deadline = System.currentTimeMillis() + timeoutMillis
    while (!onFXAndWait(cond) && System.currentTimeMillis() < deadline) {
      Thread.sleep(10)
    }
    onFXAndWait(cond)
  }

  "BusyWorker" should "reject a second task started off FX thread right after the first one" in {
    val worker  = new BusyWorker("Test", Seq.empty[javafx.scene.Node])
    val release = new CountDownLatch(1)
    val started = new AtomicInteger(0)

    // Keep FX thread occupied so that updates posted to it are not applied between the two calls.
    // Time-limited, so an implementation that waits for FX thread is delayed, but does not deadlock.
    val fxBlocked = new CountDownLatch(1)
    val unblockFX = new CountDownLatch(1)
    onFX {
      fxBlocked.countDown()
      unblockFX.await(2, TimeUnit.SECONDS)
    }
    fxBlocked.await(5, TimeUnit.SECONDS) shouldBe true

    try {
      worker.doTask("first")(new BlockingTask(release, started))
      // `busy` must be set before `doTask` returns, not later on the FX thread
      val ex = the[IllegalStateException] thrownBy worker.doTask("second")(new BlockingTask(release, started))
      ex.getMessage should (include("'first'") and include("'second'"))
    } finally {
      unblockFX.countDown()
      release.countDown()
    }

    waitUntilOnFX(!worker.busy()) shouldBe true
    started.get() shouldBe 1
  }

  it should "run only one of the tasks started concurrently from different threads" in {
    val worker   = new BusyWorker("Test", Seq.empty[javafx.scene.Node])
    val nThreads = 8
    val go       = new CountDownLatch(1)
    val release  = new CountDownLatch(1)
    val started  = new AtomicInteger(0)
    val accepted = new AtomicInteger(0)
    val rejected = new AtomicInteger(0)

    val threads = (1 to nThreads).map { i =>
      val th = new Thread(() => {
        go.await()
        try {
          worker.doTask(s"task-$i")(new BlockingTask(release, started))
          accepted.incrementAndGet()
        } catch {
          case _: IllegalStateException => rejected.incrementAndGet()
        }
        ()
      })
      th.setDaemon(true)
      th.start()
      th
    }

    try {
      go.countDown()
      threads.foreach(_.join(5000))
      accepted.get() shouldBe 1
      rejected.get() shouldBe (nThreads - 1)
    } finally {
      release.countDown()
    }

    waitUntilOnFX(!worker.busy()) shouldBe true
    started.get() shouldBe 1
  }

  it should "accept a new task once the previous one finished" in {
    val worker = new BusyWorker("Test", Seq.empty[javafx.scene.Node])

    worker.doTask("first")(() => 1).get(5, TimeUnit.SECONDS) shouldBe 1
    waitUntilOnFX(!worker.busy()) shouldBe true

    worker.doTask("second")(() => 2).get(5, TimeUnit.SECONDS) shouldBe 2
  }

  it should "allow starting a new task from `onFinish` of the previous task" in {
    val worker                                  = new BusyWorker("Test", Seq.empty[javafx.scene.Node])
    val finished                                = new CountDownLatch(1)
    val secondRan                               = new CountDownLatch(1)
    @volatile var startResult: Try[Future[Int]] = null

    worker.doTask("first")(new SimpleTask[Int] {
      override def call(): Int = 1

      override def onFinish(result: Future[Int], successful: Boolean): Unit = {
        startResult = Try(worker.doTask("second") { () =>
          secondRan.countDown()
          2
        })
        finished.countDown()
      }
    })

    finished.await(5, TimeUnit.SECONDS) shouldBe true
    startResult.isSuccess shouldBe true
    secondRan.await(5, TimeUnit.SECONDS) shouldBe true
    startResult.get.get(5, TimeUnit.SECONDS) shouldBe 2
  }

  it should "disable nodes while the task is running and re-enable them after it finished" in {
    val button  = new Button("Run")
    val worker  = new BusyWorker("Test", button)
    val running = new CountDownLatch(1)
    val release = new CountDownLatch(1)

    val future = worker.doTask("task") { () =>
      running.countDown()
      release.await(5, TimeUnit.SECONDS)
      "done"
    }

    try {
      running.await(5, TimeUnit.SECONDS) shouldBe true
      waitUntilOnFX(button.disabled()) shouldBe true
      onFXAndWait(worker.busy()) shouldBe true
    } finally {
      release.countDown()
    }

    future.get(5, TimeUnit.SECONDS) shouldBe "done"
    waitUntilOnFX(!worker.busy()) shouldBe true
    onFXAndWait(button.disabled()) shouldBe false
  }

  "BusyWorker.parentWindow" should "be None when the disabled node is not in a scene" in {
    val worker = new BusyWorker("Test", new Button("Run"))
    worker.parentWindow shouldBe None
  }

  it should "be None when the disabled node is in a scene that is not in a window" in {
    val button = new Button("Run")
    onFXAndWait(new Scene(new StackPane { children = button }))
    val worker = new BusyWorker("Test", button)
    worker.parentWindow shouldBe None
  }

  it should "be the window containing the disabled node" in {
    val button = new Button("Run")
    val stage  = onFXAndWait {
      new Stage {
        scene = new Scene(new StackPane { children = button })
      }
    }
    val worker = new BusyWorker("Test", button)
    worker.parentWindow.map(_.delegate) shouldBe Some(stage.delegate)
  }

  "BusyWorker.busy" should "not be writable by the user" in {
    val worker = new BusyWorker("Test", Seq.empty[javafx.scene.Node])
    worker.busy() shouldBe false
    assertCompiles("val b: Boolean = worker.busy()")
    assertTypeError("worker.busy() = true")
    assertTypeError("worker.busy.value = true")
  }
}
