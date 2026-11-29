package consumer

import org.typelevel.log4cats.experimental.LogOptions

import cats.effect.{IO, Resource, SyncIO}
import cats.syntax.all._
import ch.qos.logback.classic.spi.ThrowableProxy
import ch.qos.logback.classic.{Level => LogbackLevel, LoggerContext}
import munit.CatsEffectSuite
import org.slf4j.Logger
import org.typelevel.log4cats.experimental.backend.{Backend, EventMeta}
import org.typelevel.log4cats.experimental.context.{ContextSource, LogContext}
import org.typelevel.log4cats.experimental.Mdc
import org.typelevel.log4cats.experimental.encoding.{Encoder, ValueEncoding}
import org.typelevel.log4cats.experimental.pipeline.Pipeline
import org.typelevel.log4cats.experimental.slf4j.{Slf4j, Slf4jBackend, Slf4jEncoding}
import org.typelevel.log4cats.experimental.{Event, Field, Fields, Level, Scope}
import scala.collection.JavaConverters._

final class Slf4jBackendSuite extends CatsEffectSuite {
  private def recording: Resource[IO, (LoggerContext, RecordingAppender)] = Resource.make(IO {
    val context = new LoggerContext()
    context.setMDCAdapter(org.slf4j.MDC.getMDCAdapter)
    val appender = new RecordingAppender()
    appender.setContext(context)
    appender.start()
    val root = context.getLogger(Logger.ROOT_LOGGER_NAME)
    root.setLevel(LogbackLevel.TRACE)
    root.addAppender(appender)
    context.start()
    (context, appender)
  }) { case (context, _) => IO(context.stop()) }

  private def plan(context: LoggerContext): Pipeline[IO] =
    Pipeline.fromBackend[IO](Resource.eval(Slf4jBackend.acquire[IO](Slf4j.Config(native = context))))

  test("SLF4J receives name/class identity, all severities, literal messages, and the original cause") {
    recording.use { case (context, appender) =>
      val failure = new IllegalArgumentException("bad input")
      Pipeline.resource(plan(context)).use { factory =>
        for {
          named   <- factory.fromName("checkout")
          byClass <- factory.fromClass(classOf[String])
          _ <- named.trace("trace") *> named.debug("debug") *> named.info("literal {} message") *>
            named.warn("warn") *> named.error("failed", failure) *>
            named.fatal("fatal") *> byClass.info("class")
        } yield {
          val events = appender.events.iterator.asScala.toVector
          assertEquals(
            events.map(_.getLevel),
            Vector(
              LogbackLevel.TRACE,
              LogbackLevel.DEBUG,
              LogbackLevel.INFO,
              LogbackLevel.WARN,
              LogbackLevel.ERROR,
              LogbackLevel.ERROR,
              LogbackLevel.INFO
            )
          )
          assertEquals(events.take(6).map(_.getLoggerName), Vector.fill(6)("checkout"))
          assertEquals(events.last.getLoggerName, classOf[String].getName)
          assertEquals(events(2).getMessage, "literal {} message")
          assertEquals(events(2).getFormattedMessage, "literal {} message")
          assert(events(4).getThrowableProxy.asInstanceOf[ThrowableProxy].getThrowable eq failure)
        }
      }
    }
  }

  test("named construction binds native handles once and leaves captures empty") {
    recording.use { case (context, appender) =>
      val lookups = new java.util.concurrent.atomic.AtomicInteger(0)
      val factory = new org.slf4j.ILoggerFactory {
        def getLogger(name: String): org.slf4j.Logger = {
          lookups.incrementAndGet()
          context.getLogger(name)
        }
      }
      Slf4jBackend.acquire[IO](Slf4j.Config(native = factory)).flatMap { backend =>
        val output = Pipeline.fromBackend[IO](Resource.pure[IO, Backend[IO]](backend))
        Pipeline.resource(output).use { factory =>
          val safe = factory.fromName("safe")
          assertEquals(lookups.get(), 0)
          val unsafe = factory.getLoggerFromName("unsafe")
          assertEquals(lookups.get(), 1)
          for {
            logger   <- safe
            _        <- IO(assertEquals(lookups.get(), 2))
            _        <- logger.info("one") *> logger.info("two") *> unsafe.info("three")
            _        <- IO(assertEquals(lookups.get(), 2))
            bound    <- backend.bind(Scope("capture"))
            captured <- bound.capture(EventMeta(Level.Info, Scope("capture"), None, 0L))
          } yield {
            assert(bound.contextFields(captured).isEmpty)
            assertEquals(appender.events.size(), 3)
          }
        }
      }
    }
  }

  test("native per-name thresholds skip callback and encoder evaluation before preparation") {
    recording.use { case (context, appender) =>
      context.getLogger("restricted").setLevel(LogbackLevel.ERROR)
      var builds  = 0
      var encodes = 0
      val encoder = new Encoder[String] {
        def encode[V](value: String)(out: ValueEncoding[V]): V = {
          encodes += 1
          out.text(value)
        }
      }
      Pipeline.resource(plan(context)).use { factory =>
        val restricted = factory.getLoggerFromName("restricted")
        val enabled    = factory.getLoggerFromName("enabled")
        for {
          _ <- restricted.infoEvent { builds += 1; Event.body("skipped")(encoder) }
          _ <- restricted.errorEvent { builds += 1; Event.body("accepted")(encoder) }
          _ <- enabled.debug("independent threshold")
        } yield {
          assertEquals(builds, 1)
          assertEquals(encodes, 1)
          val events = appender.events.iterator.asScala.toVector
          assertEquals(events.map(_.getMessage), Vector("accepted", "independent threshold"))
          assertEquals(events.map(_.getLoggerName), Vector("restricted", "enabled"))
        }
      }
    }
  }

  test("structured fields use native objects, effective context precedence, and event-name metadata") {
    recording.use { case (context, appender) =>
      var overwrittenEncodes = 0
      val discarded = new Encoder[Int] {
        def encode[V](value: Int)(out: ValueEncoding[V]): V = {
          overwrittenEncodes += 1
          out.int64(value.toLong)
        }
      }
      val request = ContextSource.const[IO](
        LogContext(
          mdc = Mdc("request.id" -> "diagnostic", "attempt" -> "ambient"),
          fields = Fields(Field("request.id", "req-42"), Field("attempt", 2))
        )
      )
      val output = plan(context).withFields(Fields(Field("service", "checkout"), Field("attempt", 1)))
      Pipeline.resource(output, request).use { factory =>
        val logger = factory.getLoggerFromName("structured")
        logger
          .infoEvent("checkout.completed") {
            Event
              .message("complete")
              .withFields(Fields(Field("attempt", 0)(discarded), Field("attempt", 3)))
              .withMdc("attempt", "call")
              .withField("active", true)
              .withField("details", Map("count" -> Long.MaxValue))
              .withField("items", Vector(Some(1), None))
              .withField("event.name", 0)(discarded)
          }
          .map { _ =>
            val event  = appender.events.peek()
            val fields = event.getKeyValuePairs.asScala.map(kv => kv.key -> kv.value).toMap
            assertEquals(fields("attempt"), java.lang.Long.valueOf(3L))
            assertEquals(fields("active"), java.lang.Boolean.TRUE)
            assertEquals(fields("service"), "checkout")
            assertEquals(fields("request.id"), "req-42")
            assertEquals(fields("event.name"), "checkout.completed")
            val details = fields("details").asInstanceOf[java.util.Map[String, AnyRef]]
            assertEquals(details.get("count"), java.lang.Long.valueOf(Long.MaxValue))
            assertEquals(
              fields("items").asInstanceOf[java.util.List[AnyRef]].asScala.toVector,
              Vector[AnyRef](java.lang.Long.valueOf(1L), null)
            )
            assertEquals(overwrittenEncodes, 0)
            assertEquals(event.getMDCPropertyMap.get("request.id"), "diagnostic")
            assertEquals(event.getMDCPropertyMap.get("attempt"), "call")
            assertEquals(event.getMDCPropertyMap.get("event.name"), null)
          }
      }
    }
  }

  test("preparation snapshots body and fields; replay and async delivery use fresh builders") {
    recording.use { case (context, appender) =>
      val bytes  = Array[Byte](1, 2, 3)
      val output = plan(context).async(2)
      Pipeline.runtimeResource(output).use { runtime =>
        for {
          prepared <- runtime.prepare(Scope("snapshot"), Level.Info, LogOptions(Some("snapshot.event"))) { writer =>
            writer.body(Map("bytes" -> bytes))
            writer.field("bytes", bytes)
            writer.mdc("bytes", "diagnostic")
          }
          _ <- IO { bytes(0) = 99 }
          _ <- prepared.deliver.start.flatMap(_.joinWithNever)
          _ <- prepared.deliver
          _ <- runtime.flush
        } yield {
          val events = appender.events.iterator.asScala.toVector
          assertEquals(events.size, 2)
          assertEquals(events.map(_.getMessage), Vector.fill(2)("{bytes={$bytes=AQID}}"))
          events.foreach { event =>
            val fields = event.getKeyValuePairs.asScala.toVector
            assertEquals(fields.map(_.key), Vector("bytes", "event.name"))
            val encodedBytes = fields.head.value.asInstanceOf[java.util.Map[String, String]]
            assertEquals(encodedBytes.get("$bytes"), "AQID")
            assertEquals(event.getMDCPropertyMap.get("bytes"), "diagnostic")
            assertEquals(event.getMDCPropertyMap.get("event.name"), null)
            intercept[UnsupportedOperationException](encodedBytes.put("new", "value"))
          }
        }
      }
    }
  }

  test("encoding failure prevents both SLF4J output and earlier sibling emission") {
    recording.use { case (context, appender) =>
      val failure = new IllegalArgumentException("encoding failed")
      var encodes = 0
      val broken = new Encoder[String] {
        def encode[V](value: String)(out: ValueEncoding[V]): V = {
          encodes += 1
          if (encodes == 2) throw failure
          out.text(value)
        }
      }
      Pipeline.resource(plan(context) ++ plan(context)).use { factory =>
        factory.getLoggerFromName("broken").infoEvent(Event.body("body")(broken)).attempt.map { result =>
          assertEquals(result, Left(failure): Either[Throwable, Unit])
          assertEquals(encodes, 2)
          assert(appender.events.isEmpty)
        }
      }
    }
  }

  test("native builders seal and return immutable snapshots with exact scalar representations") {
    val encoding = Slf4jEncoding.native
    val obj      = encoding.obj()
    obj.put("value", encoding.int64(Long.MinValue))
    obj.put("value", encoding.int64(Long.MaxValue))
    val snapshot = obj.result().asInstanceOf[java.util.Map[String, AnyRef]]
    assertEquals(snapshot.get("value"), java.lang.Long.valueOf(Long.MaxValue))
    intercept[IllegalStateException](obj.put("later", encoding.empty))
    intercept[IllegalStateException](obj.result())
    intercept[UnsupportedOperationException](snapshot.put("later", "value"))
    val array = encoding.array()
    array.add(encoding.boolean(false))
    array.add(encoding.float64(Double.PositiveInfinity))
    array.add(encoding.float64(Double.NaN))
    array.add(encoding.empty)
    val values = array.result().asInstanceOf[java.util.List[AnyRef]]
    assertEquals(values.get(0), java.lang.Boolean.FALSE)
    assertEquals(values.get(1), java.lang.Double.valueOf(Double.PositiveInfinity))
    assert(values.get(2).asInstanceOf[java.lang.Double].isNaN)
    assertEquals(values.get(3), null)
    intercept[IllegalStateException](array.add("later"))
    intercept[UnsupportedOperationException](values.add("later"))
  }

  test("runtime native enablement sees ambient MDC and preserves typed fields") {
    recording.use { case (native, appender) =>
      native.addTurboFilter(new ch.qos.logback.classic.turbo.TurboFilter {
        override def decide(
            marker: org.slf4j.Marker,
            logger: ch.qos.logback.classic.Logger,
            level: LogbackLevel,
            format: String,
            params: Array[AnyRef],
            error: Throwable
        ): ch.qos.logback.core.spi.FilterReply =
          if (org.slf4j.MDC.get("request.id") == "accepted") ch.qos.logback.core.spi.FilterReply.ACCEPT
          else ch.qos.logback.core.spi.FilterReply.DENY
      })
      var builds = 0
      val source = ContextSource.const[IO](LogContext(mdc = Mdc("request.id" -> "accepted")))
      Pipeline
        .resource(plan(native), source)
        .use { factory =>
          factory
            .fromName("mdc-filter")
            .flatMap(_.infoEvent {
              builds += 1
              Event.message("accepted").withField("request.id", 42)
            })
        }
        .map { _ =>
          assertEquals(builds, 1)
          val event = appender.events.peek()
          assertEquals(event.getMDCPropertyMap.get("request.id"), "accepted")
          assertEquals(event.getKeyValuePairs.asScala.find(_.key == "request.id").get.value, java.lang.Long.valueOf(42))
        }
    }
  }

  test("encoded delivery preserves separate same-key values and explicit event.name MDC") {
    import org.typelevel.log4cats.experimental.backend.EncodedEvent
    recording.use { case (native, appender) =>
      for {
        backend <- Slf4jBackend.acquire[IO](Slf4j.Config(native = native))
        bound   <- backend.bind(Scope("encoded"))
        meta = EventMeta(Level.Info, Scope("encoded"), Some("native.event"), 1L)
        captured <- bound.capture(meta)
        _ <- bound.emit(
          EncodedEvent[bound.Repr](
            meta,
            bound.encoding.text("encoded"), {
              val fields = bound.encoding.obj()
              fields.put("id", bound.encoding.int64(42))
              fields.result()
            },
            None,
            Mdc("id" -> "diagnostic", "event.name" -> "diagnostic.event")
          ),
          captured
        )
      } yield {
        val event  = appender.events.peek()
        val fields = event.getKeyValuePairs.asScala.map(kv => kv.key -> kv.value).toMap
        assertEquals(fields("id"), java.lang.Long.valueOf(42))
        assertEquals(fields("event.name"), "native.event")
        assertEquals(
          event.getMDCPropertyMap.asScala.toMap,
          Map("id" -> "diagnostic", "event.name" -> "diagnostic.event")
        )
      }
    }
  }

  test("pipeline logging honors the configured native or MDC-aware policy") {
    import cats.effect.Ref
    recording.use { case (native, appender) =>
      native.addTurboFilter(new ch.qos.logback.classic.turbo.TurboFilter {
        override def decide(
            marker: org.slf4j.Marker,
            logger: ch.qos.logback.classic.Logger,
            level: LogbackLevel,
            format: String,
            params: Array[AnyRef],
            error: Throwable
        ): ch.qos.logback.core.spi.FilterReply =
          if (org.slf4j.MDC.get("query.request") == "accepted") ch.qos.logback.core.spi.FilterReply.ACCEPT
          else ch.qos.logback.core.spi.FilterReply.DENY
      })
      for {
        reads <- Ref.of[IO, Int](0)
        source = ContextSource(reads.update(_ + 1).as(LogContext(mdc = Mdc("query.request" -> "accepted"))))
        aware  = Pipeline.fromBackend[IO](Resource.eval(Slf4jBackend.acquire[IO](Slf4j.Config(native = native))))
        cheap = Pipeline.fromBackend[IO](
          Resource.eval(Slf4jBackend.acquire[IO](Slf4j.Config(native = native, enablement = Slf4j.Enablement.Native)))
        )
        _        <- Pipeline.resource(aware, source).use(_.getLoggerFromName("aware").info("accepted"))
        _        <- Pipeline.resource(cheap, source).use(_.getLoggerFromName("native").info("rejected"))
        captured <- reads.get
      } yield {
        // The pipeline captures its shared sources before native acceptance, in either mode.
        assertEquals(captured, 2)
        assertEquals(appender.events.size(), 1)
      }
    }
  }
  test("overlay uses delivery-time thread MDC for prepared replay and encoded emission") {
    import org.typelevel.log4cats.experimental.backend.EncodedEvent
    implicit val console: cats.effect.std.Console[SyncIO] = new cats.effect.std.Console[SyncIO] {
      private def unexpected[A]: SyncIO[A] = SyncIO.raiseError(new AssertionError("unexpected console use"))
      def readLineWithCharset(charset: java.nio.charset.Charset): SyncIO[String] = unexpected
      def print[A](a: A)(implicit S: cats.Show[A]): SyncIO[Unit]                 = unexpected
      def println[A](a: A)(implicit S: cats.Show[A]): SyncIO[Unit]               = unexpected
      def error[A](a: A)(implicit S: cats.Show[A]): SyncIO[Unit]                 = unexpected
      def errorln[A](a: A)(implicit S: cats.Show[A]): SyncIO[Unit]               = unexpected
    }
    recording.use { case (native, appender) =>
      IO {
        val previous = org.slf4j.MDC.getCopyOfContextMap
        try {
          org.slf4j.MDC.clear()
          org.slf4j.MDC.put("legacy", "producer")
          val config = Slf4j.Config(native = native, mdcPolicy = Slf4j.MdcPolicy.Overlay)
          val plan = Pipeline
            .fromBackend[SyncIO](Resource.eval(Slf4jBackend.acquire[SyncIO](config)))
            .withMdc(Mdc("id" -> "default"))
          Pipeline
            .runtimeResource(plan)
            .use { runtime =>
              for {
                prepared <- runtime.prepare(Scope("prepared-overlay"), Level.Info, LogOptions()) { writer =>
                  writer.mdc("id", "call")
                }
                _ <- SyncIO {
                  assert(appender.events.isEmpty)
                  org.slf4j.MDC.put("legacy", "delivery")
                  org.slf4j.MDC.put("id", "thread")
                }
                _ <- prepared.deliver
                _ <- SyncIO {
                  assertEquals(
                    org.slf4j.MDC.getCopyOfContextMap.asScala.toMap,
                    Map("legacy" -> "delivery", "id" -> "thread")
                  )
                  org.slf4j.MDC.put("legacy", "replay")
                }
                _ <- prepared.deliver
              } yield ()
            }
            .unsafeRunSync()
          val backend  = Slf4jBackend.acquire[SyncIO](config).unsafeRunSync()
          val bound    = backend.bind(Scope("encoded-overlay")).unsafeRunSync()
          val meta     = EventMeta(Level.Info, Scope("encoded-overlay"), None, 1L)
          val captured = bound.capture(meta).unsafeRunSync()
          bound
            .emit(
              EncodedEvent[bound.Repr](
                meta,
                bound.encoding.text("encoded"),
                bound.encoding.obj().result(),
                None,
                Mdc("id" -> "encoded")
              ),
              captured
            )
            .unsafeRunSync()
          val events = appender.events.asScala.toVector
          assertEquals(
            events.map(_.getMDCPropertyMap.asScala.toMap),
            Vector(
              Map("legacy" -> "delivery", "id" -> "call"),
              Map("legacy" -> "replay", "id"   -> "call"),
              Map("legacy" -> "replay", "id"   -> "encoded")
            )
          )
          assertEquals(org.slf4j.MDC.getCopyOfContextMap.asScala.toMap, Map("legacy" -> "replay", "id" -> "thread"))
        } finally
          if (previous == null) org.slf4j.MDC.clear() else org.slf4j.MDC.setContextMap(previous)
      }
    }
  }

  test("marker metadata survives async fan-out and repeatable prepared delivery") {
    import cats.effect.Ref
    import ch.qos.logback.classic.turbo.TurboFilter
    import ch.qos.logback.core.spi.FilterReply
    import org.typelevel.log4cats.experimental.{LogOptions, Logger => EffectLogger}
    import org.typelevel.log4cats.experimental.backend.EncodedEvent
    import org.typelevel.log4cats.experimental.value.{Value, ValueBackend}
    import org.typelevel.log4cats.experimental.slf4j.syntax._

    recording.use { case (context, appender) =>
      val alert = org.slf4j.MarkerFactory.getDetachedMarker("ALERT")
      val filter = new TurboFilter {
        override def decide(
            marker: org.slf4j.Marker,
            logger: ch.qos.logback.classic.Logger,
            level: LogbackLevel,
            format: String,
            params: Array[AnyRef],
            cause: Throwable
        ): FilterReply =
          if (marker eq alert) FilterReply.ACCEPT else FilterReply.NEUTRAL
      }
      filter.start()
      context.addTurboFilter(filter)
      context.getLogger("alerts").setLevel(LogbackLevel.OFF)
      var builds = 0
      for {
        seen <- Ref.of[IO, Vector[EncodedEvent[Value]]](Vector.empty)
        valueOutput = Pipeline.fromBackend[IO](
          Resource.pure(ValueBackend[IO](event => seen.update(_ :+ event), IO.unit, (_, _) => IO.pure(true)))
        )
        _ <- Pipeline
          .runtimeResource(
            (Pipeline.fromBackend[IO](
              Resource.eval(Slf4jBackend.acquire[IO](Slf4j.Config(native = context)))
            ) ++ valueOutput).async(4)
          )
          .use { runtime =>
            val logger: EffectLogger[IO] = runtime.getLoggerFromName("alerts")
            for {
              _ <- logger.withMarker(alert).errorEvent("alert.raised") {
                builds += 1
                Event.message("queued").withMdc("request", "req-1").withField("attempt", 1)
              }
              delivery <- runtime.prepare(
                Scope("alerts"),
                Level.Info,
                LogOptions(Some("alert.prepared"), Slf4j.marker(alert))
              ) { writer =>
                builds += 1
                writer.body("prepared")
                writer.field("attempt", 2)
              }
              _ <- delivery.deliver *> delivery.deliver *> runtime.flush
            } yield ()
          }
        values <- seen.get
      } yield {
        assertEquals(builds, 2)
        val events = appender.events.iterator.asScala.toVector
        assertEquals(events.map(_.getMessage), Vector("queued", "prepared", "prepared"))
        assertEquals(events.head.getMDCPropertyMap.get("request"), "req-1")
        events.foreach(event => assert(event.getMarkerList.get(0) eq alert))
        assertEquals(values.map(_.body), Vector(Value.Text("queued"), Value.Text("prepared"), Value.Text("prepared")))
        assertEquals(values.head.fields, Value.Obj(Map("attempt" -> Value.Int64(1))))
        assertEquals(values.head.mdc.values, Map("request" -> "req-1"))
      }
    }
  }

  test("already encoded SLF4J emission retains marker-aware acceptance") {
    import ch.qos.logback.classic.turbo.TurboFilter
    import ch.qos.logback.core.spi.FilterReply
    import org.typelevel.log4cats.experimental.backend.EncodedEvent

    recording.use { case (context, appender) =>
      val marker = org.slf4j.MarkerFactory.getDetachedMarker("ALERT")
      context.getLogger("encoded.alerts").setLevel(LogbackLevel.OFF)
      val filter = new TurboFilter {
        override def decide(
            value: org.slf4j.Marker,
            logger: ch.qos.logback.classic.Logger,
            level: LogbackLevel,
            format: String,
            params: Array[AnyRef],
            cause: Throwable
        ): FilterReply =
          if (value eq marker) FilterReply.ACCEPT else FilterReply.NEUTRAL
      }
      filter.start()
      context.addTurboFilter(filter)
      for {
        backend <- Slf4jBackend.acquire[IO](Slf4j.Config(native = context))
        bound   <- backend.bind(Scope("encoded.alerts"))
        meta = EventMeta(Level.Info, Scope("encoded.alerts"), None, 0L, Slf4j.marker(marker))
        captured <- bound.capture(meta)
        _ <- bound.emit(
          EncodedEvent[bound.Repr](meta, bound.encoding.text("encoded"), bound.encoding.obj().result(), None),
          captured
        )
      } yield {
        val event = appender.events.iterator.asScala.toVector.head
        assertEquals(event.getMessage, "encoded")
        assert(event.getMarkerList.get(0) eq marker)
      }
    }
  }

}
