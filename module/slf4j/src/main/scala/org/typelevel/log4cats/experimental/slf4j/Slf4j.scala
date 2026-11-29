package org.typelevel.log4cats.experimental.slf4j

import cats.effect.{Sync, SyncIO}
import org.slf4j.Marker
import org.typelevel.vault.{Key, Vault}
import org.slf4j.{ILoggerFactory, LoggerFactory => JLoggerFactory}
import org.typelevel.log4cats.experimental.{Logger, LoggerFactory, Scope}
import org.typelevel.log4cats.experimental.context.ContextSource

object Slf4j {

  private val markerKey: Key[Marker] = Key.newKey[SyncIO, Marker].unsafeRunSync()

  def marker(value: Marker): Vault = Vault.empty.insert(markerKey, value)

  private[experimental] def markerFrom(attachments: Vault): Option[Marker] = attachments.lookup(markerKey)

  final case class Config(
      native: ILoggerFactory = JLoggerFactory.getILoggerFactory,
      enablement: Enablement = Enablement.MdcAware,
      mdcPolicy: MdcPolicy = MdcPolicy.Isolate
  )

  /** Controls how logical MDC interacts with existing native thread MDC. */
  sealed trait MdcPolicy

  object MdcPolicy {

    /** Hide existing thread entries during MDC-aware checks and emission. */
    case object Isolate extends MdcPolicy

    /** Retain thread entries, with logical MDC winning collisions. */
    case object Overlay extends MdcPolicy
  }

  /** Selects which context is available during early native acceptance checks. */
  sealed trait Enablement

  object Enablement {

    /** Read logical context and install its MDC before checking. This is the default. */
    case object MdcAware extends Enablement

    /**
      * Call the native check with existing thread state, without reading logical context or installing
      * MDC. Providers may still run their native filters. Logical context is read only if enabled.
      */
    case object Native extends Enablement
  }

  def factory[F[_]: Sync]: LoggerFactory[F] =
    factory(Config())

  def factory[F[_]: Sync](config: Config): LoggerFactory[F] =
    factory(ContextSource.empty[F], config)

  def factory[F[_]](context: ContextSource[F], config: Config = Config())(implicit F: Sync[F]): LoggerFactory[F] =
    new LoggerFactory[F] {
      def fromName(name: String): F[Logger[F]] = F.delay(getLoggerFromName(name))
      def getLoggerFromName(name: String): Logger[F] =
        new Slf4jLogger[F](
          config.native.getLogger(Scope(name).name),
          context,
          config.enablement,
          config.mdcPolicy
        )
    }
}
