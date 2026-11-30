package org.typelevel.log4cats.experimental.slf4j

import cats.effect.Sync
import cats.syntax.all._
import org.typelevel.log4cats.experimental.context.{ContextSource, LogContext}
import org.slf4j.{Logger, MDC, Marker}
import org.slf4j.event.{KeyValuePair, Level => JLevel}
import org.typelevel.log4cats.experimental.{Body, Fields, Level, LogOptions, Mdc, RecordWriter}
import org.typelevel.log4cats.experimental.internal.AccumulatingRecordWriter
import scala.collection.JavaConverters._

private[experimental] final class Slf4jLogger[F[_]](
    native: Logger,
    context: ContextSource[F],
    enablement: Slf4j.Enablement = Slf4j.Enablement.MdcAware,
    mdcPolicy: Slf4j.MdcPolicy = Slf4j.MdcPolicy.Isolate
)(implicit F: Sync[F])
    extends org.typelevel.log4cats.experimental.Logger[F] {
  def log(level: Level, options: LogOptions, write: RecordWriter => Unit): F[Unit] = {
    val eventName = options.eventName
    val marker    = Slf4j.markerFrom(options.attachments)
    val accepted = enablement match {
      case Slf4j.Enablement.Native =>
        nativeCheck(level, marker).flatMap {
          case false => F.pure(Option.empty[LogContext])
          case true  => F.defer(context.current).map(data => Some(data): Option[LogContext])
        }
      case Slf4j.Enablement.MdcAware =>
        F.defer(context.current).flatMap { data =>
          accepts(level, data.mdc, marker).map(enabled => if (enabled) Some(data) else None)
        }
    }
    accepted.flatMap {
      case None => F.unit
      case Some(ambient) =>
        F.delay(AccumulatingRecordWriter.capture(write)).flatMap { record =>
          prepare(
            level,
            eventName,
            record.body,
            ambient.fields ++ record.fields,
            record.cause,
            ambient.mdc ++ record.mdc,
            marker
          ).flatten
        }
    }
  }

  def accepts(level: Level, mdc: Mdc = Mdc.empty, marker: Option[Marker] = None): F[Boolean] = enablement match {
    case Slf4j.Enablement.Native => nativeCheck(level, marker)
    case Slf4j.Enablement.MdcAware =>
      F.delay(withMdc(mdc.values)(isEnabled(level, marker)))
  }

  private def nativeCheck(level: Level, marker: Option[Marker]): F[Boolean] = F.delay(isEnabled(level, marker))

  private def isEnabled(level: Level, marker: Option[Marker]): Boolean = marker match {
    case None => native.isEnabledForLevel(severity(level))
    case Some(value) =>
      level match {
        case Level.Trace               => native.isTraceEnabled(value)
        case Level.Debug               => native.isDebugEnabled(value)
        case Level.Info                => native.isInfoEnabled(value)
        case Level.Warn                => native.isWarnEnabled(value)
        case Level.Error | Level.Fatal => native.isErrorEnabled(value)
      }
  }

  def prepare(
      level: Level,
      eventName: Option[String],
      body: Body,
      fields: Fields,
      cause: Option[Throwable],
      mdc: Mdc,
      marker: Option[Marker] = None
  ): F[F[Unit]] = F.delay {
    val message = renderBody(body.encode(Slf4jEncoding.native))
    emitPrepared(level, eventName, message, encodeFields(fields, eventName), cause, mdc, marker)
  }

  private def encodeFields(fields: Fields, eventName: Option[String]): Vector[KeyValuePair] = {
    val values   = Vector.newBuilder[KeyValuePair]
    val selected = eventName.fold(fields)(_ => fields.filterNames(_ != "event.name"))
    selected.writeTo(
      Slf4jEncoding.native,
      new org.typelevel.log4cats.experimental.encoding.FieldSink[AnyRef] {
        def put(name: String, value: AnyRef): Unit = {
          values += new KeyValuePair(name, value)
          ()
        }
      }
    )
    values.result()
  }

  def emitEncoded(
      level: Level,
      eventName: Option[String],
      body: AnyRef,
      fields: AnyRef,
      cause: Option[Throwable],
      mdc: Mdc,
      marker: Option[Marker] = None
  ): F[Unit] = F.defer {
    val values = fields match {
      case values: java.util.Map[_, _] =>
        values.asScala.iterator.map { case (name, value) =>
          new KeyValuePair(name.asInstanceOf[String], value)
        }.toVector
      case _ => throw new IllegalArgumentException("encoded SLF4J fields must be an object")
    }
    val selected = if (eventName.isDefined) values.filterNot(_.key == "event.name") else values
    emitPrepared(level, eventName, renderBody(body), selected, cause, mdc, marker)
  }

  private def emitPrepared(
      level: Level,
      eventName: Option[String],
      message: String,
      fields: Vector[KeyValuePair],
      cause: Option[Throwable],
      mdc: Mdc,
      marker: Option[Marker] = None
  ): F[Unit] =
    F.delay {
      withMdc(mdc.values) {
        // Builders and MDC installation stay within one synchronous emission, including replay.
        // atLevel performs a marker-free check and could discard marker-accepted events.
        if (marker.isEmpty || isEnabled(level, marker)) {
          val builder = (if (marker.isDefined) native.makeLoggingEventBuilder(severity(level))
                         else native.atLevel(severity(level))).setMessage(message)
          marker.foreach(value => builder.addMarker(value))
          fields.foreach(field => builder.addKeyValue(field.key, field.value))
          eventName.foreach(name => builder.addKeyValue("event.name", name))
          cause.foreach(error => builder.setCause(error))
          builder.log()
        }
      }
    }

  private def withMdc[A](fields: Map[String, String])(use: => A): A = {
    val previous = MDC.getCopyOfContextMap
    try {
      mdcPolicy match {
        case Slf4j.MdcPolicy.Isolate => MDC.setContextMap(fields.asJava)
        case Slf4j.MdcPolicy.Overlay => fields.foreach { case (key, value) => MDC.put(key, value) }
      }
      use
    } finally
      if (previous == null) MDC.clear() else MDC.setContextMap(previous)
  }

  private def renderBody(value: AnyRef): String = if (value == null) "" else value.toString

  private def severity(level: Level): JLevel = level match {
    case Level.Trace               => JLevel.TRACE
    case Level.Debug               => JLevel.DEBUG
    case Level.Info                => JLevel.INFO
    case Level.Warn                => JLevel.WARN
    case Level.Error | Level.Fatal => JLevel.ERROR
  }
}
