package com.mezze.language.typechecker

import java.nio.file.Paths
import com.mezze.language.parser.MezzeParser
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import kotlin.test.assertFailsWith
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue

class EffectHandlerUsageValidationTest {
    private lateinit var parser: MezzeParser
    private lateinit var typeChecker: TypeChecker

    @BeforeEach
    fun setUp() {
        parser = MezzeParser()
        typeChecker = TypeChecker()
        // Enable strict mode for effect handler validation tests
        System.setProperty("mezze.typecheck.strict", "true")
    }
    
    @AfterEach
    fun tearDown() {
        // Clean up system property
        System.clearProperty("mezze.typecheck.strict")
    }

    @Test
    fun `test direct effect handler call in expression should fail`() {
        val source = """
            effect Log where {
              info : {msg: Str} -> {} <Log>
            }
            
            impl Log for BasicLogger where {
              info : {msg: Str} -> {} = {msg} -> {}
            }
            
            let result = BasicLogger.info {msg = "This should fail"}
        """.trimIndent()

        val parsedModule = parser.parseParsedModule(source, "test.mz")
        
        
        
        
        // A performer is no value: its operations run when its effect is performed, never by calling it.
        val e = assertFailsWith<TypeCheckError> { typeChecker.typeCheck(parsedModule, Paths.get(".")) }
        assertTrue(e.message!!.contains("is a performer, not a value"), e.message)
    }

    @Test
    fun `test effect handler call in do block should fail`() {
        val source = """
            effect Log where {
              info : {msg: Str} -> {} <Log>
            }
            
            impl Log for BasicLogger where {
              info : {msg: Str} -> {} = {msg} -> {}
            }
            
            let program = do
              BasicLogger.info {msg = "This should fail"}
              42
        """.trimIndent()

        val parsedModule = parser.parseParsedModule(source, "test.mz")
        
        
        
        
        // A performer is no value: its operations run when its effect is performed, never by calling it.
        val e = assertFailsWith<TypeCheckError> { typeChecker.typeCheck(parsedModule, Paths.get(".")) }
        assertTrue(e.message!!.contains("is a performer, not a value"), e.message)
    }

    @Test
    fun `test effect handler call in function should fail`() {
        val source = """
            effect Log where {
              info : {msg: Str} -> {} <Log>
            }
            
            impl Log for BasicLogger where {
              info : {msg: Str} -> {} = {msg} -> {}
            }
            
            let myFunction = {msg: Str} -> BasicLogger.info {msg = msg}
        """.trimIndent()

        val parsedModule = parser.parseParsedModule(source, "test.mz")
        
        
        
        
        // A performer is no value: its operations run when its effect is performed, never by calling it.
        val e = assertFailsWith<TypeCheckError> { typeChecker.typeCheck(parsedModule, Paths.get(".")) }
        assertTrue(e.message!!.contains("is a performer, not a value"), e.message)
    }

    @Test
    fun `test effect handler call inside perform should succeed when wrapped in function`() {
        val source = """
            effect Log where {
              info : {msg: Str} -> {} <Log>
            }

            impl Log for BasicLogger where {
              info : {msg: Str} -> {} = {msg} -> {}
            }

            let result = {} -> perform BasicLogger in Log.info {msg = "This should work"}
        """.trimIndent()

        val parsedModule = parser.parseParsedModule(source, "test.mz")

        // This should succeed because perform is wrapped in a function
        typeChecker.typeCheck(parsedModule, Paths.get("."))
    }

    @Test
    fun `test effect handler call inside same type impl is refused`() {
        val source = """
            effect Log where {
              info : {msg: Str} -> {} <Log>,
              debug : {msg: Str} -> {} <Log>
            }

            impl Log for BasicLogger where {
              info : {msg: Str} -> {} = {msg} -> {},
              debug : {msg: Str} -> {} = {msg} -> {}
            }

            impl Log for EnhancedLogger where {
              info : {msg: Str} -> {} = {msg} -> BasicLogger.info {msg = "[ENHANCED] $(msg)"},
              debug : {msg: Str} -> {} = {msg} -> BasicLogger.debug {msg = "[DEBUG] $(msg)"}
            }
        """.trimIndent()

        val parsedModule = parser.parseParsedModule(source, "test.mz")
        
        // Calling BasicLogger.info is calling the impl, which no program may do: perform Log.info instead.
        // A performer is no value: its operations run when its effect is performed, never by calling it.
        val e = assertFailsWith<TypeCheckError> { typeChecker.typeCheck(parsedModule, Paths.get(".")) }
        assertTrue(e.message!!.contains("is a performer, not a value"), e.message)
    }

    @Test
    fun `test cross-effect handler call inside impl should fail`() {
        val source = """
            effect Log where {
              info : {msg: Str} -> {} <Log>
            }
            
            effect Console where {
              print : {msg: Str} -> {} <Console>
            }
            
            impl Log for BasicLogger where {
              info : {msg: Str} -> {} = {msg} -> {}
            }
            
            impl Console for Terminal where {
              print : {msg: Str} -> {} = {msg} -> {}
            }
            
            impl Log for BadLogger where {
              info : {msg: Str} -> {} = {msg} -> Terminal.print {msg = msg}  # This should fail
            }
        """.trimIndent()

        val parsedModule = parser.parseParsedModule(source, "test.mz")
        
        
        
        // A performer is no value: its operations run when its effect is performed, never by calling it.
        val e = assertFailsWith<TypeCheckError> { typeChecker.typeCheck(parsedModule, Paths.get(".")) }
        assertTrue(e.message!!.contains("'Terminal' is a performer, not a value"), e.message)
    }

    @Test
    fun `test abstract effect call inside impl should succeed`() {
        val source = """
            effect Log where {
              info : {msg: Str} -> {} <Log>
            }
            
            effect Console where {
              print : {msg: Str} -> {} <Console>
            }
            
            impl Console for Terminal where {
              print : {msg: Str} -> {} = {msg} -> {}
            }
            
            impl Log for ConsoleLogger where {
              info : {msg: Str} -> {} = {msg} -> Console.print {msg = "[LOG] $(msg)"}
            }
        """.trimIndent()

        val parsedModule = parser.parseParsedModule(source, "test.mz")
        
        // This should succeed because Console.print is an abstract effect call,
        // not a direct handler call
        typeChecker.typeCheck(parsedModule, Paths.get("."))
    }

    @Test
    fun `test nested effect handler calls should fail`() {
        val source = """
            effect Log where {
              info : {msg: Str} -> {} <Log>
            }
            
            impl Log for BasicLogger where {
              info : {msg: Str} -> {} = {msg} -> {}
            }
            
            let outerFunction = {msg: Str} -> do
              let innerFunction = {innerMsg: Str} -> BasicLogger.info {msg = innerMsg}
              innerFunction {innerMsg = msg}
        """.trimIndent()

        val parsedModule = parser.parseParsedModule(source, "test.mz")
        
        
        
        
        // A performer is no value: its operations run when its effect is performed, never by calling it.
        val e = assertFailsWith<TypeCheckError> { typeChecker.typeCheck(parsedModule, Paths.get(".")) }
        assertTrue(e.message!!.contains("is a performer, not a value"), e.message)
    }

    @Test
    fun `test effect handler in conditional should fail`() {
        val source = """
            effect Log where {
              info : {msg: Str} -> {} <Log>
            }
            
            impl Log for BasicLogger where {
              info : {msg: Str} -> {} = {msg} -> {}
            }
            
            let conditionalLog = {condition: Bool, msg: Str} -> 
              if condition then BasicLogger.info {msg = msg} else {}
        """.trimIndent()

        val parsedModule = parser.parseParsedModule(source, "test.mz")
        
        
        
        
        // A performer is no value: its operations run when its effect is performed, never by calling it.
        val e = assertFailsWith<TypeCheckError> { typeChecker.typeCheck(parsedModule, Paths.get(".")) }
        assertTrue(e.message!!.contains("is a performer, not a value"), e.message)
    }

    @Test
    fun `test effect handler in match expression should fail`() {
        val source = """
            effect Log where {
              info : {msg: Str} -> {} <Log>
            }
            
            impl Log for BasicLogger where {
              info : {msg: Str} -> {} = {msg} -> {}
            }
            
            type LogLevel = | Info, Debug |
            
            let matchLog = {level: LogLevel, msg: Str} -> match level is
              Info -> BasicLogger.info {msg = msg}
              Debug -> {}
        """.trimIndent()

        val parsedModule = parser.parseParsedModule(source, "test.mz")
        
        
        
        
        // A performer is no value: its operations run when its effect is performed, never by calling it.
        val e = assertFailsWith<TypeCheckError> { typeChecker.typeCheck(parsedModule, Paths.get(".")) }
        assertTrue(e.message!!.contains("is a performer, not a value"), e.message)
    }

    @Test
    fun `test multiple effect handlers of same type called directly are refused`() {
        val source = """
            effect Log where {
              info : {msg: Str} -> {} <Log>
            }
            
            impl Log for BasicLogger where {
              info : {msg: Str} -> {} = {msg} -> {}
            }
            
            impl Log for FileLogger where {
              info : {msg: Str} -> {} = {msg} -> {}
            }
            
            impl Log for CompositeLogger where {
              info : {msg: Str} -> {} = {msg} -> do
                BasicLogger.info {msg = "[BASIC] $(msg)"}
                FileLogger.info {msg = "[FILE] $(msg)"}
            }
        """.trimIndent()

        val parsedModule = parser.parseParsedModule(source, "test.mz")
        
        // Calling BasicLogger.info and FileLogger.info is calling the impls, which no program may do.
        // A performer is no value: its operations run when its effect is performed, never by calling it.
        val e = assertFailsWith<TypeCheckError> { typeChecker.typeCheck(parsedModule, Paths.get(".")) }
        assertTrue(e.message!!.contains("is a performer, not a value"), e.message)
    }

    @Test
    fun `test effect handler call with perform syntax should succeed`() {
        val source = """
            effect Log where {
              info : {msg: Str} -> {} <Log>
            }
            
            impl Log for BasicLogger where {
              info : {msg: Str} -> {} = {msg} -> {}
            }

            let logMessage = {msg: Str} -> perform BasicLogger in Log.info {msg = msg}

            # Wrap in function to avoid top-level <*> restriction
            let testFn = {} -> do
              logMessage {msg = "Hello"}
              logMessage {msg = "World"}
              42
        """.trimIndent()

        val parsedModule = parser.parseParsedModule(source, "test.mz")

        // This should succeed because Log.info is called with proper perform syntax
        typeChecker.typeCheck(parsedModule, Paths.get("."))
    }

    @Test
    fun `test complex nested perform should succeed`() {
        val source = """
            effect Log where {
              info : {msg: Str} -> {} <Log>
            }
            
            effect Console where {
              print : {msg: Str} -> {} <Console>
            }
            
            impl Log for BasicLogger where {
              info : {msg: Str} -> {} = {msg} -> {}
            }
            
            impl Console for Terminal where {
              print : {msg: Str} -> {} = {msg} -> {}
            }

            # Wrap in function to avoid top-level <*> restriction
            let testFn = {} -> do
              perform BasicLogger in Log.info {msg = "Starting"}
              perform Terminal in Console.print {msg = "Processing"}
              perform BasicLogger in Log.info {msg = "Done"}
              "completed"
        """.trimIndent()

        val parsedModule = parser.parseParsedModule(source, "test.mz")

        // This should succeed because all effect calls use proper perform syntax
        typeChecker.typeCheck(parsedModule, Paths.get("."))
    }
}
