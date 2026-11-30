package org.typelevel.log4cats.experimental.pipeline

import org.typelevel.log4cats.experimental.LogOptions

import cats.effect.{Deferred, IO, IOLocal, Ref, Resource}
import cats.syntax.all._
import munit.CatsEffectSuite
import org.typelevel.log4cats.experimental.backend.{Backend, BoundBackend, EncodedEvent, EventMeta}
import org.typelevel.log4cats.experimental.context.ContextSource
import org.typelevel.log4cats.experimental.encoding.{Encoder, ValueEncoding}
import org.typelevel.log4cats.experimental.value.{Value, ValueBackend}
import org.typelevel.log4cats.experimental.{Field, Fields, Level, Scope}

final class DeliveryContractSuite extends CatsEffectSuite {
  private def output(backend: Backend[IO]): Pipeline[IO] =
    Pipeline.fromBackend[IO](Resource.pure[IO, Backend[IO]](backend))

  test("prepared replay retains the occurrence without reacquiring, capturing, constructing or encoding") {
    var constructions = 0
    var encodes       = 0
    var message       = "first"
    val encoder = new Encoder[String] {
      def encode[V](value: String)(out: ValueEncoding[V]): V = {
        encodes += 1
        out.text(value)
      }
    }
    for {
      acquisitions <- Ref.of[IO, Int](0)
      contexts     <- Ref.of[IO, Int](0)
      captures     <- Ref.of[IO, Int](0)
      events       <- Ref.of[IO, Vector[EncodedEvent[Value]]](Vector.empty)
      backend = ValueBackend[IO](
        e => events.update(_ :+ e),
        captures.update(_ + 1).as(()),
        (_, _) => IO.pure(true)
      )
      plan   = Pipeline.fromBackend[IO](Resource.eval(acquisitions.update(_ + 1).as[Backend[IO]](backend)))
      source = ContextSource.fromFields(contexts.update(_ + 1).as(Fields.empty))
      _ <- Pipeline.runtimeResource(plan, source).use { runtime =>
        val prepare = runtime.prepare(Scope("replay"), Level.Info, LogOptions()) { writer =>
          constructions += 1
          writer.body(message)(encoder)
        }
        for {
          before <- (contexts.get, captures.get, events.get).tupled
          _ <- IO {
            assertEquals(before, (0, 0, Vector.empty[EncodedEvent[Value]]))
            assertEquals((constructions, encodes), (0, 0))
          }
          delivery <- prepare
          _        <- IO { message = "second" }
          _        <- delivery.deliver *> delivery.deliver
          counts   <- (acquisitions.get, contexts.get, captures.get).tupled
          _ <- IO {
            assertEquals(counts, (1, 1, 1))
            assertEquals((constructions, encodes), (1, 1))
          }
          next <- prepare
          _    <- next.deliver
        } yield ()
      }
      counts   <- (acquisitions.get, contexts.get, captures.get).tupled
      recorded <- events.get
    } yield {
      assertEquals(counts, (1, 2, 2))
      assertEquals((constructions, encodes), (2, 2))
      assertEquals(recorded.map(_.body), Vector[Value](Value.Text("first"), Value.Text("first"), Value.Text("second")))
      assertEquals(recorded(0).meta, recorded(1).meta)
    }
  }

  test("callback and context construction failures are suspended before any emission") {
    val callbackFailure = new IllegalArgumentException("callback")
    val contextFailure  = new IllegalStateException("context")
    for {
      events <- Ref.of[IO, Int](0)
      backend = ValueBackend[IO](_ => events.update(_ + 1), IO.pure(()), (_, _) => IO.pure(true))
      result <- Pipeline.runtimeResource(output(backend)).use { runtime =>
        val logger = runtime.getLoggerFromName("callback-failure")
        val effect = logger.log(Level.Info, LogOptions(), _ => throw callbackFailure)
        effect.attempt
      }
      failingSource = new ContextSource[IO] {
        def current: IO[org.typelevel.log4cats.experimental.context.LogContext] = throw contextFailure
      }
      contextResult <- Pipeline.runtimeResource(output(backend), failingSource).use { runtime =>
        val logger = runtime.getLoggerFromName("context-failure")
        logger.info("unreachable").attempt
      }
      count <- events.get
    } yield {
      assertEquals(result, Left(callbackFailure): Either[Throwable, Unit])
      assertEquals(contextResult, Left(contextFailure): Either[Throwable, Unit])
      assertEquals(count, 0)
    }
  }

  test("backend state stays typed and private while projected fields merge before acceptance") {
    for {
      steps  <- Ref.of[IO, Vector[String]](Vector.empty)
      events <- Ref.of[IO, Vector[EncodedEvent[Value]]](Vector.empty)
      first = new BoundBackend[IO] {
        type Repr    = Value
        type Context = String
        val encoding: ValueEncoding[Value]                  = ValueEncoding.value
        def capture(meta: EventMeta): IO[String]            = steps.update(_ :+ "capture-first").as("first")
        override def contextFields(context: String): Fields = Fields(Field("capture", context))
        def accepts(meta: EventMeta, context: String): IO[Boolean] =
          steps.update(_ :+ "accept-first") *> IO { assertEquals(context, "first"); true }
        def emit(event: EncodedEvent[Value], context: String): IO[Unit] =
          IO(assertEquals(context, "first")) *> steps.update(_ :+ "emit") *> events.update(_ :+ event)
      }
      second = new BoundBackend[IO] {
        type Repr    = Value
        type Context = Int
        def encoding: ValueEncoding[Value]               = throw new AssertionError("rejected encoding accessed")
        def capture(meta: EventMeta): IO[Int]            = steps.update(_ :+ "capture-second").as(2)
        override def contextFields(context: Int): Fields = Fields(Field("capture", "second"), Field("count", context))
        def accepts(meta: EventMeta, context: Int): IO[Boolean] =
          steps.update(_ :+ "accept-second") *> IO { assertEquals(context, 2); false }
        def emit(event: EncodedEvent[Value], context: Int): IO[Unit] =
          IO.raiseError(new AssertionError("rejected output emitted"))
      }
      source = ContextSource.fromFields(steps.update(_ :+ "ambient").as(Fields(Field("capture", "ambient"))))
      _ <- Pipeline.runtimeResource(output(Backend.constant(first)) ++ output(Backend.constant(second)), source).use {
        runtime =>
          runtime.getLoggerFromName("captures").log(Level.Warn, LogOptions(Some("captured.event")), _.body("ok"))
      }
      recordedSteps <- steps.get
      recorded      <- events.get
    } yield {
      assertEquals(
        recordedSteps,
        Vector("ambient", "capture-first", "capture-second", "accept-first", "accept-second", "emit")
      )
      assertEquals(recorded.size, 1)
      assertEquals(
        recorded.head.fields,
        Value.Obj(Map("capture" -> Value.Text("second"), "count" -> Value.Int64(2))): Value
      )
    }
  }

  test("typed captures and their projected fields survive queued prepared replay without recapture") {
    for {
      local    <- IOLocal("worker")
      captures <- Ref.of[IO, Int](0)
      emitted  <- Ref.of[IO, Vector[(String, String, Value)]](Vector.empty)
      backend = new BoundBackend[IO] {
        type Repr    = Value
        type Context = String
        val encoding: ValueEncoding[Value]                         = ValueEncoding.value
        def capture(meta: EventMeta): IO[String]                   = captures.update(_ + 1) *> local.get
        override def contextFields(context: String): Fields        = Fields(Field("trace", context))
        def accepts(meta: EventMeta, context: String): IO[Boolean] = IO.pure(true)
        def emit(event: EncodedEvent[Value], context: String): IO[Unit] =
          local.get.flatMap(actual => emitted.update(_ :+ ((context, actual, event.fields))))
      }
      _ <- Pipeline.runtimeResource(output(Backend.constant(backend)).async(2)).use { runtime =>
        for {
          _        <- local.set("producer")
          prepared <- runtime.prepare(Scope("typed"), Level.Info, LogOptions())(_.body("record"))
          _        <- local.set("consumer")
          _        <- prepared.deliver *> prepared.deliver
          _        <- runtime.flush
        } yield ()
      }
      count   <- captures.get
      records <- emitted.get
    } yield {
      assertEquals(count, 1)
      assertEquals(
        records,
        Vector.fill(2)(("producer", "worker", Value.Obj(Map("trace" -> Value.Text("producer"))): Value))
      )
    }
  }

  test("contextual rejection by every backend skips the writer and encoding") {
    for {
      captures <- Ref.of[IO, Int](0)
      rejected = new BoundBackend[IO] {
        type Context = Unit
        type Repr    = Value
        def encoding: ValueEncoding[Value]     = throw new AssertionError("rejected encoding accessed")
        def capture(meta: EventMeta): IO[Unit] = captures.update(_ + 1).as(())
        def accepts(meta: EventMeta, context: Unit): IO[Boolean] = IO.pure(false)
        def emit(event: EncodedEvent[Value], context: Unit): IO[Unit] =
          IO.raiseError(new AssertionError("rejected output emitted"))
      }
      _ <- Pipeline.runtimeResource(output(Backend.constant(rejected))).use { runtime =>
        val logger = runtime.getLoggerFromName("rejected")
        logger.log(Level.Info, LogOptions(), _ => throw new AssertionError("rejected writer invoked"))
      }
      count <- captures.get
    } yield assertEquals(count, 1)
  }

  test("delivery stays sequential and continues after a failed output") {
    val failure = new RuntimeException("emit failed") { override def printStackTrace(): Unit = () }
    for {
      emitted <- Ref.of[IO, Vector[String]](Vector.empty)
      first  = ValueBackend[IO](_ => emitted.update(_ :+ "first"), IO.pure(()), (_, _) => IO.pure(true))
      broken = ValueBackend[IO](_ => throw failure, IO.pure(()), (_, _) => IO.pure(true))
      later  = ValueBackend[IO](_ => emitted.update(_ :+ "later"), IO.pure(()), (_, _) => IO.pure(true))
      result <- Pipeline
        .runtimeResource(
          output(first) ++ output(broken) ++ output(later)
        )
        .use { runtime =>
          val logger = runtime.getLoggerFromName("sequential")
          logger.info("event")
        }
        .attempt
      seen <- emitted.get
    } yield {
      assertEquals(result, Right(()): Either[Throwable, Unit])
      assertEquals(seen, Vector("first", "later"))
    }
  }

  test("cancellation during emission propagates to the delivery fiber") {
    for {
      started <- Deferred[IO, Unit]
      backend = ValueBackend[IO](
        _ => started.complete(()).void *> IO.never[Unit],
        IO.pure(()),
        (_, _) => IO.pure(true)
      )
      _ <- Pipeline.runtimeResource(output(backend)).use { runtime =>
        val logger = runtime.getLoggerFromName("cancel")
        for {
          fiber  <- logger.info("wait").start
          _      <- started.get
          _      <- fiber.cancel
          result <- fiber.join
        } yield assert(result.isCanceled)
      }
    } yield ()
  }

  test("MDC branch defaults, sources, and call overrides stay independent through prepared replay") {
    import org.typelevel.log4cats.experimental.Mdc
    import org.typelevel.log4cats.experimental.context.LogContext
    for {
      seen  <- Ref.of[IO, Vector[EncodedEvent[Value]]](Vector.empty)
      local <- IOLocal(LogContext(Mdc("id" -> "ambient"), Fields(Field("id", 2))))
      sink = ValueBackend[IO](e => seen.update(_ :+ e), IO.unit, (_, _) => IO.pure(true))
      branch = Pipeline
        .fromBackend[IO](Resource.pure[IO, Backend[IO]](sink))
        .withFields(Fields(Field("id", 1)))
      plan = (branch.withMdc(Mdc("branch" -> "left", "id" -> "default")) ++
        branch.withMdc(Mdc("branch" -> "right", "id" -> "default")))
        .filterContext(c => c.mdc.values("id") == "call")
      _ <- Pipeline.runtimeResource(plan, ContextSource(local.get)).use { runtime =>
        for {
          prepared <- runtime.prepare(Scope("channels"), Level.Info, LogOptions()) { writer =>
            writer.mdc("id", "call")
            writer.field("id", 3)
          }
          _ <- local.set(LogContext(Mdc("id" -> "changed")))
          _ <- prepared.deliver *> prepared.deliver
        } yield ()
      }
      events <- seen.get
    } yield {
      assertEquals(events.map(_.mdc.values("branch")), Vector("left", "right", "left", "right"))
      assert(events.forall(_.mdc.values("id") == "call"))
      assert(events.forall(_.fields == Value.Obj(Map("id" -> Value.Int64(3)))))
    }
  }

  test("recovery isolates sibling outputs and keeps queued records and replay running") {
    import org.typelevel.log4cats.experimental.pipeline.{DeliveryFailure, DeliveryFailurePolicy}
    val failure = new RuntimeException("transient sink")
    for {
      attempts <- Ref.of[IO, Int](0)
      seen     <- Ref.of[IO, Vector[String]](Vector.empty)
      reports  <- Ref.of[IO, Vector[DeliveryFailure]](Vector.empty)
      broken = ValueBackend[IO](
        _ =>
          attempts.getAndUpdate(_ + 1).flatMap {
            case 0 => IO.raiseError(failure)
            case _ => seen.update(_ :+ "recovered")
          },
        IO.unit,
        (_, _) => IO.pure(true)
      )
      later  = ValueBackend[IO](_ => seen.update(_ :+ "sibling"), IO.unit, (_, _) => IO.pure(true))
      policy = DeliveryFailurePolicy.reportAndContinue[IO](e => reports.update(_ :+ e))
      plan   = (output(broken) ++ output(later)).async(2).withDeliveryFailurePolicy(policy)
      _ <- Pipeline.runtimeResource(plan).use { runtime =>
        for {
          prepared <- runtime.prepare(Scope("recover"), Level.Warn, LogOptions(Some("event")))(_.body("payload"))
          _        <- prepared.deliver *> runtime.flush
          _        <- prepared.deliver *> runtime.flush
          _        <- runtime.getLoggerFromName("recover").info("later record")
        } yield ()
      }
      all    <- seen.get
      errors <- reports.get
    } yield {
      assertEquals(all, Vector("sibling", "recovered", "sibling", "recovered", "sibling"))
      assertEquals(errors, Vector(DeliveryFailure(Level.Warn, Scope("recover"), Some("event"), failure)))
    }
  }

  test("default recovery continues to synchronous siblings and later records") {
    val failure = new RuntimeException("default recovery") {
      override def printStackTrace(): Unit = ()
    }
    for {
      count <- Ref.of[IO, Int](0)
      broken = ValueBackend[IO](_ => IO.raiseError(failure), IO.unit, (_, _) => IO.pure(true))
      later  = ValueBackend[IO](_ => count.update(_ + 1), IO.unit, (_, _) => IO.pure(true))
      _ <- Pipeline.resource(output(broken) ++ output(later)).use { factory =>
        val logger = factory.getLoggerFromName("default")
        logger.info("one") *> logger.info("two")
      }
      delivered <- count.get
    } yield assertEquals(delivered, 2)
  }

  test("branch policies override enclosing defaults and reporter failure does not stop siblings") {
    import org.typelevel.log4cats.experimental.pipeline.DeliveryFailurePolicy
    val error = new RuntimeException("sink") { override def printStackTrace(): Unit = () }
    val reporterError = new RuntimeException("reporter") {
      override def printStackTrace(): Unit = ()
    }
    for {
      seen    <- Ref.of[IO, Int](0)
      reports <- Ref.of[IO, Int](0)
      broken = ValueBackend[IO](_ => IO.raiseError(error), IO.unit, (_, _) => IO.pure(true))
      later  = ValueBackend[IO](_ => seen.update(_ + 1), IO.unit, (_, _) => IO.pure(true))
      recovering = output(broken).withDeliveryFailurePolicy(DeliveryFailurePolicy.reportAndContinue[IO] { _ =>
        reports.update(_ + 1) *> IO.raiseError(reporterError)
      })
      _ <- Pipeline
        .resource((recovering ++ output(later)).withDeliveryFailurePolicy(DeliveryFailurePolicy.stderr[IO]))
        .use(_.getLoggerFromName("branch").info("event"))
      count    <- seen.get
      attempts <- reports.get
    } yield {
      assertEquals(count, 1)
      assertEquals(attempts, 1)
    }
  }

  test("delivery recovery does not swallow callback, encoder, context or preparation errors") {
    import org.typelevel.log4cats.experimental.pipeline.DeliveryFailurePolicy
    val error = new RuntimeException("programming error")
    for {
      reports   <- Ref.of[IO, Int](0)
      emissions <- Ref.of[IO, Int](0)
      backend = ValueBackend[IO](_ => emissions.update(_ + 1), IO.unit, (_, _) => IO.pure(true))
      plan = output(backend).withDeliveryFailurePolicy(
        DeliveryFailurePolicy.reportAndContinue[IO](_ => reports.update(_ + 1))
      )
      _ <- Pipeline.resource(plan).use { factory =>
        val logger  = factory.getLoggerFromName("strict-construction")
        val encoder = new Encoder[Int] { def encode[V](value: Int)(out: ValueEncoding[V]): V = throw error }
        for {
          callback <- logger.log(Level.Info, LogOptions(), _ => throw error).attempt
          encoding <- logger.log(Level.Info, LogOptions(), _.field("broken", 1)(encoder)).attempt
          _ <- IO {
            assertEquals(callback, Left(error): Either[Throwable, Unit])
            assertEquals(encoding, Left(error): Either[Throwable, Unit])
          }
        } yield ()
      }
      context <- Pipeline
        .resource(plan, ContextSource.fromFields(IO.raiseError[Fields](error)))
        .use(_.getLoggerFromName("strict-context").info("event"))
        .attempt
      reported  <- reports.get
      delivered <- emissions.get
    } yield {
      assertEquals(context, Left(error): Either[Throwable, Unit])
      assertEquals(reported, 0)
      assertEquals(delivered, 0)
    }
  }

  test("self-canceling delivery still terminates the worker without reporting it as an error") {
    import org.typelevel.log4cats.experimental.pipeline.internal.AsyncDeliveryQueue
    for {
      reports <- Ref.of[IO, Int](0)
      backend = ValueBackend[IO](_ => IO.canceled, IO.unit, (_, _) => IO.pure(true))
      allocated <- Pipeline
        .runtimeResource(
          output(backend)
            .async(1)
            .withDeliveryFailurePolicy(DeliveryFailurePolicy.reportAndContinue[IO](_ => reports.update(_ + 1)))
        )
        .allocated
      (runtime, close) = allocated
      _        <- runtime.getLoggerFromName("canceling").info("event")
      flushed  <- runtime.flush.attempt
      closed   <- close.attempt
      reported <- reports.get
    } yield {
      assert(flushed.swap.exists(_.isInstanceOf[AsyncDeliveryQueue.WorkerCanceled]))
      assert(closed.swap.exists(_.isInstanceOf[AsyncDeliveryQueue.WorkerCanceled]))
      assertEquals(reported, 0)
    }
  }
}
