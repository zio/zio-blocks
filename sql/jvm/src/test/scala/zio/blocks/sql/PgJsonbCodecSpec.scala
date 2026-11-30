package zio.blocks.sql

import zio.blocks.schema.Schema
import zio.blocks.schema.json.JsonCodec
import zio.test.*

import java.sql.DriverManager

/**
 * Manual PostgreSQL integration coverage for [[DbCodec.jsonb]] and
 * [[DbCodec.jsonbOption]].
 *
 * This suite runs when PostgreSQL is reachable at `DB_URL` (or when
 * `PG_JSONB_INTEGRATION=1` forces it), and skips otherwise. It proves that
 * `DbValue.DbJsonb` writes into a real `jsonb` column without the driver's
 * `stringtype=unspecified` setting.
 *
 * Connection variables mirror the other PostgreSQL suites: `DB_URL`,
 * `DB_USERNAME`, `DB_PASSWORD`.
 */
object PgJsonbCodecSpec extends ZIOSpecDefault {

  private val url =
    sys.env.getOrElse("DB_URL", "jdbc:postgresql://localhost:32886/postgres")
  private val user     = sys.env.getOrElse("DB_USERNAME", "postgres")
  private val password = sys.env.getOrElse("DB_PASSWORD", "postgres")

  private lazy val postgresAvailable: Boolean =
    try {
      Class.forName("org.postgresql.Driver")
      val conn = DriverManager.getConnection(url, user, password)
      try true
      finally conn.close()
    } catch {
      case _: Throwable => false
    }

  private val enabled: Boolean =
    sys.env.get("PG_JSONB_INTEGRATION").exists(v => v == "1" || v.equalsIgnoreCase("true")) ||
      postgresAvailable

  private final case class Payload(message: String, count: Int)

  private object Payload {
    implicit val schema: Schema[Payload]       = Schema.derived
    implicit val jsonCodec: JsonCodec[Payload] = schema.jsonCodec
  }

  def spec: Spec[TestEnvironment, Any] = suite("PgJsonbCodecSpec (runs when PostgreSQL is reachable)")(
    test("DbCodec.jsonb writes into a jsonb column without stringtype=unspecified") {
      if (!enabled) assertCompletes
      else {
        Class.forName("org.postgresql.Driver")
        val conn = DriverManager.getConnection(url, user, password)
        try {
          val create = conn.createStatement()
          try {
            create.executeUpdate("DROP TABLE IF EXISTS pg_jsonb_codec_spec")
            create.executeUpdate(
              "CREATE TABLE pg_jsonb_codec_spec (id INTEGER PRIMARY KEY, payload JSONB NOT NULL)"
            )
          } finally create.close()

          val codec  = DbCodec.jsonb[Payload]
          val insert = conn.prepareStatement(
            "INSERT INTO pg_jsonb_codec_spec (id, payload) VALUES (?, ?)"
          )
          try {
            insert.setInt(1, 1)
            codec.writeValue(new JdbcParamWriter(insert), 2, Payload("hello", 2))
            insert.executeUpdate()
          } finally insert.close()

          val select = conn.prepareStatement(
            "SELECT payload FROM pg_jsonb_codec_spec WHERE id = 1"
          )
          try {
            val rs = select.executeQuery()
            try {
              val hasRow  = rs.next()
              val decoded = if (hasRow) codec.readValue(new JdbcResultReader(rs), 1) else null
              assertTrue(hasRow, decoded == Payload("hello", 2))
            } finally rs.close()
          } finally select.close()
        } finally conn.close()
      }
    },
    test("DbCodec.jsonbOption writes SQL NULL and a jsonb value") {
      if (!enabled) assertCompletes
      else {
        Class.forName("org.postgresql.Driver")
        val conn = DriverManager.getConnection(url, user, password)
        try {
          val create = conn.createStatement()
          try {
            create.executeUpdate("DROP TABLE IF EXISTS pg_jsonb_option_spec")
            create.executeUpdate(
              "CREATE TABLE pg_jsonb_option_spec (id INTEGER PRIMARY KEY, payload JSONB)"
            )
          } finally create.close()

          val codec  = DbCodec.jsonbOption[Payload]
          val insert = conn.prepareStatement(
            "INSERT INTO pg_jsonb_option_spec (id, payload) VALUES (?, ?)"
          )
          try {
            insert.setInt(1, 1)
            codec.writeValue(new JdbcParamWriter(insert), 2, None)
            insert.executeUpdate()
            insert.setInt(1, 2)
            codec.writeValue(new JdbcParamWriter(insert), 2, Some(Payload("world", 3)))
            insert.executeUpdate()
          } finally insert.close()

          val select = conn.prepareStatement(
            "SELECT id, payload FROM pg_jsonb_option_spec ORDER BY id"
          )
          try {
            val rs = select.executeQuery()
            try {
              val reader = new JdbcResultReader(rs)
              val row1   = rs.next()
              val first  = if (row1) codec.readValue(reader, 2) else None
              val row2   = rs.next()
              val second = if (row2) codec.readValue(reader, 2) else None
              assertTrue(row1, row2, first == None, second == Some(Payload("world", 3)))
            } finally rs.close()
          } finally select.close()
        } finally conn.close()
      }
    }
  )
}
