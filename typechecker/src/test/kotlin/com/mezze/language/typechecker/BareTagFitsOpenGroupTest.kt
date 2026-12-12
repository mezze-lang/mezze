package com.mezze.language.typechecker

import com.mezze.language.parser.MezzeParser
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Paths

/**
 * A tag no type in scope claims is a group of its own: `Silent`, with `LogLevel` not imported, is `| Silent |`. A value of
 * that group is within a type written open (`LogLevel`, `| Error, …, Silent, ... |`), so it goes wherever that type is asked:
 * a config built earlier and handed to the server, a spread override, an annotation. Writing the tag at the site already
 * worked, since the position names the type; building the value first made it fail.
 */
class BareTagFitsOpenGroupTest {
    private lateinit var parser: MezzeParser
    private lateinit var tc: TypeChecker

    @BeforeEach fun s() {
        ModuleResolver.clearCache(); TypeChecker.clearCache()
        parser = MezzeParser(); tc = TypeChecker()
    }

    private fun err(src: String): String? =
        try { tc.typeCheck(parser.parseParsedModule(src.trimIndent(), "t.mz"), Paths.get("."), enablePrelude = true); null }
        catch (e: TypeCheckError) { e.message }

    @Test fun `a config built with Silent and no annotation goes to the server`() {
        assertNull(err("""
            use std::effects::log::{ Console, println }
            use std::effects::http::{ HttpServer, HelidonHttpServerWith, router, response_ok_text }

            let config = { port = 8081, host = "127.0.0.1", workers = 0, stream_bodies = False, helidon_print_log = Silent }

            let app = router { path = "" }
              .get { path = "/", handler = { ... } -> response_ok_text { body = "hi" } }
              .otherwise { fallback = { ... } -> { status = 404, body = "nothing here" } }

            let main = {} -> perform Console in perform HelidonHttpServerWith { config } in match HttpServer.serve { handler = app } is
              Ok { ... } -> println { msg = "serving" }
              Err { ... } -> println { msg = "could not start" }
        """))
    }

    @Test fun `a level bound first goes into a spread of the default config`() {
        assertNull(err("""
            use std::effects::http::{ default_server_config }

            let level = Silent
            let config = { ...default_server_config, helidon_print_log = level }
            let main = {} -> config.port
        """))
    }

    @Test fun `a config record built first meets the annotation it is bound under`() {
        assertNull(err("""
            use std::effects::http::{ ServerConfig }

            let literal = { port = 1, host = "h", workers = 0, stream_bodies = False, helidon_print_log = Silent }
            let typed: ServerConfig = literal
            let main = {} -> typed.port
        """))
    }

    @Test fun `a tag the closed type does not list is still refused`() {
        val message = err("""
            type Severity = | Low, High |

            let level = Silent
            let f = { sev: Severity } -> 1
            let main = {} -> f { sev = level }
        """)
        assertNotNull(message)
        assertTrue("Silent" in message!! || "Severity" in message, message)
    }

    @Test fun `an open value does not go where a closed type is asked`() {
        assertNotNull(err("""
            type Severity = | Low, High |

            let f = { sev: Severity } -> 1
            let g = { lvl: | Low, High, ... | } -> f { sev = lvl }
            let main = {} -> 1
        """))
    }
}
