package com.mezze.language.parser.regress

object Expected {
    val rows: List<Pair<Case, String>> = listOf(
        Case("A", "parse", "let x = )") to
            "ERR Expected an expression, but got ')' @8 1:9 P0101_EXPECTED_TOKEN []",
        Case("A", "parse", "let x = \"a \$(1 +) b\"") to
            "ERR in string interpolation: Expected expression after '+' operator @15 1:16 P0101_EXPECTED_TOKEN []",
        Case("A", "parse", "let x = if 1 then") to
            "ERR Expected an expression, but got end of file @17 1:18 P0101_EXPECTED_TOKEN []",
        Case("A", "parse", "let x = 99999999999999999999") to
            "ERR Integer literal '99999999999999999999' is out of range for a 64-bit integer (max 9223372036854775807). @8 1:9 P0125_INTEGER_LITERAL_OUT_OF_RANGE []",
        Case("A", "parse", "let x = 99999999999999999999n") to
            "ERR Natural-number literal '99999999999999999999n' is out of range for a 64-bit integer (max 9223372036854775807). @8 1:9 P0125_INTEGER_LITERAL_OUT_OF_RANGE []",
        Case("A", "parse", "let x = `") to
            "ERR a quote is a backtick followed by parentheses: `( \u2026 ) @9 1:10 P0136_MALFORMED_QUOTE []",
        Case("A", "parse", "let x = `a") to
            "ERR a quote is a backtick followed by parentheses: `( \u2026 ) @9 1:10 P0136_MALFORMED_QUOTE []",
        Case("A", "parse", "let x = perform") to
            "ERR Expected identifier but got end of file @15 1:16 P0101_EXPECTED_TOKEN []",
        Case("A", "parse", "let x = (1 *)") to
            "ERR Expected expression after '*' operator @11 1:12 P0101_EXPECTED_TOKEN []",
        Case("A", "parse", "let x = (1 +)") to
            "ERR Expected expression after '+' operator @11 1:12 P0101_EXPECTED_TOKEN []",
        Case("A", "parse", "let x = (1 -)") to
            "ERR Expected expression after '-' operator @11 1:12 P0101_EXPECTED_TOKEN []",
        Case("A", "parse", "let x = {a = 1 +}") to
            "ERR Expected expression after '+' operator @15 1:16 P0101_EXPECTED_TOKEN []",
        Case("A", "parse", "let y = f { a = \"a \$(1 +)\" }") to
            "ERR in string interpolation: Expected expression after '+' operator @23 1:24 P0101_EXPECTED_TOKEN []",
        Case("A", "parse", "let y = [1, \"a \$(1 +)\"]") to
            "ERR in string interpolation: Expected expression after '+' operator @19 1:20 P0101_EXPECTED_TOKEN []",
        Case("A", "parse", "let y = 1 + \"a \$(1 +)\"") to
            "ERR in string interpolation: Expected expression after '+' operator @19 1:20 P0101_EXPECTED_TOKEN []",
        Case("A", "rec", "let y = (1 *)\nlet z = 2") to
            "decls=ParsedIntLit@t.mz:2:9-2:9 errors=Expected expression after '*' operator @11 1:12 P0101_EXPECTED_TOKEN []",
        Case("A", "parse", "let x = ()") to
            "ERR Mezze has no `()`: the empty value is the empty record, `{}` @8 1:9 P0108_EMPTY_PARENTHESES [write `{}`; a function of no parameters is `{} -> \u2026`]",
        Case("A", "parse", "let x = () -> 1") to
            "ERR A lambda's parameters go in braces: `{} -> \u2026`, not `() -> \u2026` @8 1:9 P0108_EMPTY_PARENTHESES [write `{} -> \u2026` with no parameters, or `{ x, y } -> \u2026` with them]",
        Case("A", "parse", "let x = let") to
            "ERR Cannot use 'let' here. To sequence multiple statements, wrap them in a 'do' block @8 1:9 P0101_EXPECTED_TOKEN []",
        Case("A", "parse", "let x = 3.") to
            "ERR Expected a declaration (`let`, `type`, `newtype`, `effect`, `ability`, `impl` or `use`), but got '.' @9 1:10 P0101_EXPECTED_TOKEN []",
        Case("B", "parse", "let = 1") to
            "ERR A `let` binds a name or a `{ \u2026 }` destructuring pattern, but got '=' @4 1:5 P0128_INVALID_LET_BINDING_TARGET [name the binding, e.g. `let x = ...`]",
        Case("B", "parse", "let 5 = 1") to
            "ERR A `let` binds a name or a `{ \u2026 }` destructuring pattern, but got number '5' @4 1:5 P0128_INVALID_LET_BINDING_TARGET [name the binding, e.g. `let x = ...`]",
        Case("B", "parse", "let \"s\" = 1") to
            "ERR A `let` binds a name or a `{ \u2026 }` destructuring pattern, but got string @4 1:5 P0128_INVALID_LET_BINDING_TARGET [name the binding, e.g. `let x = ...`]",
        Case("B", "parse", "let\n= 1") to
            "ERR The name must be on the same line as `let`. @3 1:4 P0126_DECL_NAME_ON_NEW_LINE [write the declaration on one line, e.g. `let name \u2026`]",
        Case("B", "parse", "let") to
            "ERR A `let` binds a name or a `{ \u2026 }` destructuring pattern, but got end of file @3 1:4 P0128_INVALID_LET_BINDING_TARGET [name the binding, e.g. `let x = ...`]",
        Case("B", "parse", "let x =") to
            "ERR Expected an expression, but got end of file @7 1:8 P0101_EXPECTED_TOKEN []",
        Case("B", "parse", "let x = [1 2]") to
            "ERR Expected ',' between seq elements or ']' to close seq, but got number '2' @11 1:12 P0101_EXPECTED_TOKEN []",
        Case("B", "parse", "let x = [1, \"a\" \"b\"]") to
            "ERR Expected ',' between seq elements or ']' to close seq, but got string @16 1:17 P0101_EXPECTED_TOKEN []",
        Case("B", "parse", "type T = | ") to
            "ERR Expected '{' but got '|' @9 1:10 P0101_EXPECTED_TOKEN []",
        Case("B", "parse", "type T = | A,") to
            "ERR Expected '{' but got '|' @9 1:10 P0101_EXPECTED_TOKEN []",
        Case("B", "parse", "type") to
            "ERR Expected the type's name after `type`, but got end of file @4 1:5 P0101_EXPECTED_TOKEN [a type is written `type Name = \u2026`]",
        Case("B", "parse", "let x: = 1") to
            "ERR Expected a type, but got '=' @7 1:8 P0101_EXPECTED_TOKEN []",
        Case("B", "parse", "let x: { a: Int = 1") to
            "ERR Expected `,` or `}` after the record type field `a`, but got '=' @16 1:17 P0101_EXPECTED_TOKEN [fields are separated by commas: `{ a: Type, other: Type }`, the record type's `{` is at line 1, column 8]",
        Case("B", "parse", "let f = { a: Int, } ->") to
            "ERR Expected an expression, but got end of file @22 1:23 P0101_EXPECTED_TOKEN []",
        Case("B", "parse", "let x = match 1 is\n  5 -> 1\n  foo bar") to
            "ERR A call's arguments go in braces, by name: `foo { \u2026 }` @34 3:7 P0118_NAMED_ARGS_REQUIRED [write `foo { <name> = bar }`, `<name>` stands for the name `foo` gives its parameter]",
        Case("B", "parse", "let x = match 1 is\n  3.5x -> 1") to
            "ERR Expected '->' but got 'x' @24 2:6 P0101_EXPECTED_TOKEN []",
        Case("B", "parse", "let x = match 1 is\n  [1 2] -> 1") to
            "ERR Expected ',' to continue the list pattern or ']' to end it, but got number '2' @24 2:6 P0101_EXPECTED_TOKEN []",
        Case("B", "parse", "let x = do\n  x = 1\n  x") to
            "ERR A binding starts with `let`: write `let x = \u2026` @13 2:3 P0101_EXPECTED_TOKEN [write `let x = 1`]",
        Case("B", "rec", "let x = do\n  x = 1\n  x") to
            "decls= errors=A binding starts with `let`: write `let x = \u2026` @13 2:3 P0101_EXPECTED_TOKEN [write `let x = 1`]",
        Case("B", "rec", "let a = 1\nlet = 2\nlet b = 3") to
            "decls=ParsedIntLit@t.mz:1:9-1:9,ParsedIntLit@t.mz:3:9-3:9 errors=A `let` binds a name or a `{ \u2026 }` destructuring pattern, but got '=' @14 2:5 P0128_INVALID_LET_BINDING_TARGET [name the binding, e.g. `let x = ...`]",
        Case("C", "parse", "let f = {x} -> x") to
            "OK ParsedLambda@t.mz:1:9-1:16",
        Case("C", "parse", "let f = {x}\n\n-> x") to
            "OK ParsedLambda@t.mz:1:9-3:4",
        Case("C", "parse", "let r = {a = {b = 1}}") to
            "OK ParsedRecordLit@t.mz:1:9-1:21",
        Case("C", "parse", "let f = {a = {b}} -> a") to
            "ERR Expected `,` or `}` after `a` in the lambda's parameters, but got '=' @11 1:12 P0101_EXPECTED_TOKEN [these braces are read as a lambda's parameters because of the `->` at line 1, column 19, if they are a record, that `->` (or a `}` before it) does not belong]",
        Case("C", "parse", "let r = {a = 1") to
            "ERR Expected `,` or `}` after the field `a`, but got end of file @14 1:15 P0101_EXPECTED_TOKEN [fields are separated by commas, and the record ends with `}`: `{ a = 1, b = 2 }`]",
        Case("C", "parse", "let f = {x") to
            "ERR Expected `,` or `}` after the field `x`, but got end of file @10 1:11 P0101_EXPECTED_TOKEN [fields are separated by commas, and the record ends with `}`: `{ a = 1, b = 2 }`]",
        Case("C", "parse", "let f = {x} ->") to
            "ERR Expected an expression, but got end of file @14 1:15 P0101_EXPECTED_TOKEN []",
        Case("C", "parse", "let g = h {x = {y}} -> 1") to
            "ERR Expected `,` or `}` after `x` in the lambda's parameters, but got '=' @13 1:14 P0101_EXPECTED_TOKEN [these braces are read as a lambda's parameters because of the `->` at line 1, column 21, if they are a record, that `->` (or a `}` before it) does not belong]",
        Case("C", "rec", "let a = }\nlet f = {x} -> x") to
            "decls=ParsedLambda@t.mz:2:9-2:16 errors=Expected an expression, but got '}' @8 1:9 P0101_EXPECTED_TOKEN []",
        Case("C", "rec", "let s = \"}\"\nlet f = {x} -> x\nlet r = {x = 1}") to
            "decls=ParsedStringLit@t.mz:1:9-1:11,ParsedLambda@t.mz:2:9-2:16,ParsedRecordLit@t.mz:3:9-3:15 errors=",
        Case("C", "rec", "let a = {x = 1}}\nlet f = {x} -> x") to
            "decls=ParsedLambda@t.mz:2:9-2:16 errors=Unexpected '}': the declaration before it is complete without it @15 1:16 P0101_EXPECTED_TOKEN [remove it, or put it where it belongs in that declaration]",
        Case("D", "parse", "let caf\u00e9 = 1") to
            "OK ParsedIntLit@t.mz:1:12-1:12",
        Case("D", "parse", "let \u5909\u6570 = 2") to
            "OK ParsedIntLit@t.mz:1:10-1:10",
        Case("D", "tok", "let caf\u00e9 = 1") to
            "LET'let'@0/1:1 IDENTIFIER'caf\u00e9'@4/1:5 ASSIGN'='@9/1:10 INTEGER'1'@11/1:12 EOF''@12/1:13",
        Case("D", "tok", "let \u5909\u6570 = 2") to
            "LET'let'@0/1:1 IDENTIFIER'\u5909\u6570'@4/1:5 ASSIGN'='@7/1:8 INTEGER'2'@9/1:10 EOF''@10/1:11",
        Case("D", "tok", "let x\u0661 = 1") to
            "LET'let'@0/1:1 IDENTIFIER'x\u0661'@4/1:5 ASSIGN'='@7/1:8 INTEGER'1'@9/1:10 EOF''@10/1:11",
        Case("D", "tok", "let \u0661x = 1") to
            "LET'let'@0/1:1 INTEGER'\u0661'@4/1:5 IDENTIFIER'x'@5/1:6 ASSIGN'='@7/1:8 INTEGER'1'@9/1:10 EOF''@10/1:11",
        Case("D", "tok", "\u0661") to
            "INTEGER'\u0661'@0/1:1 EOF''@1/1:2",
        Case("D", "tok", "let x = '\u03b1") to
            "LET'let'@0/1:1 IDENTIFIER'x'@4/1:5 ASSIGN'='@6/1:7 IDENTIFIER''\u03b1'@8/1:9 EOF''@10/1:11",
        Case("D", "tok", "'\u03b1 'b") to
            "IDENTIFIER''\u03b1'@0/1:1 IDENTIFIER''b'@3/1:4 EOF''@5/1:6",
        Case("D", "tok", "let \ud835\udc31 = 1") to
            "LET'let'@0/1:1 ERROR'\ud835'@4/1:5 ERROR'\udc31'@5/1:6 ASSIGN'='@7/1:8 INTEGER'1'@9/1:10 EOF''@10/1:11",
        Case("D", "tok", "x\ud835\udc31y") to
            "IDENTIFIER'x'@0/1:1 ERROR'\ud835'@1/1:2 ERROR'\udc31'@2/1:3 IDENTIFIER'y'@3/1:4 EOF''@4/1:5",
        Case("D", "tok", "\ufefflet x = 1") to
            "ERROR'\ufeff'@0/1:1 LET'let'@1/1:2 IDENTIFIER'x'@5/1:6 ASSIGN'='@7/1:8 INTEGER'1'@9/1:10 EOF''@10/1:11",
        Case("D", "parse", "\ufefflet x = 1") to
            "ERR Unexpected character '\ufeff' @0 1:1 P0002_UNEXPECTED_CHARACTER []",
        Case("D", "tok", "let a = 1\r\nlet b = 2\r\n") to
            "LET'let'@0/1:1 IDENTIFIER'a'@4/1:5 ASSIGN'='@6/1:7 INTEGER'1'@8/1:9 NEWLINE'\\n'@10/1:11 LET'let'@11/2:1 IDENTIFIER'b'@15/2:5 ASSIGN'='@17/2:7 INTEGER'2'@19/2:9 NEWLINE'\\n'@21/2:11 EOF''@22/3:1",
        Case("D", "tok", "let a = 1\n\tlet b = 2\n\t\tx") to
            "LET'let'@0/1:1 IDENTIFIER'a'@4/1:5 ASSIGN'='@6/1:7 INTEGER'1'@8/1:9 NEWLINE'\\n'@9/1:10 LET'let'@11/2:2 IDENTIFIER'b'@15/2:6 ASSIGN'='@17/2:8 INTEGER'2'@19/2:10 NEWLINE'\\n'@20/2:11 IDENTIFIER'x'@23/3:3 EOF''@24/3:4",
        Case("D", "parse", "let a = 1\r\nlet = 2") to
            "ERR A `let` binds a name or a `{ \u2026 }` destructuring pattern, but got '=' @15 2:5 P0128_INVALID_LET_BINDING_TARGET [name the binding, e.g. `let x = ...`]",
        Case("D", "tok", "1_000.5_0 3//4 1_0 2n 7//8") to
            "FLOAT'1000.50'@0/1:1 FRACTION'3//4'@10/1:11 INTEGER'10'@15/1:16 NAT'2'@19/1:20 FRACTION'7//8'@22/1:23 EOF''@26/1:27",
        Case("D", "tok", "let x = \"abc") to
            "LET'let'@0/1:1 IDENTIFIER'x'@4/1:5 ASSIGN'='@6/1:7 ERROR'Unterminated string'@8/1:9 EOF''@12/1:13",
        Case("D", "tok", "let x = \"a\nb\" 1") to
            "LET'let'@0/1:1 IDENTIFIER'x'@4/1:5 ASSIGN'='@6/1:7 STRING'\"a\\nb\"'@8/1:9 INTEGER'1'@14/2:4 EOF''@15/2:5",
        Case("D", "tok", "let x = 1 #x") to
            "LET'let'@0/1:1 IDENTIFIER'x'@4/1:5 ASSIGN'='@6/1:7 INTEGER'1'@8/1:9 ERROR'A comment must have a space after `#` (write `# x\u2026` not `#x\u2026`)'@10/1:11 EOF''@12/1:13",
        Case("D", "tok", "#x") to
            "ERROR'A comment must have a space after `#` (write `# x\u2026` not `#x\u2026`)'@0/1:1 EOF''@2/1:3",
        Case("D", "tok", "## ok\n# ok\n#") to
            "COMMENT'## ok'@0/1:1 NEWLINE'\\n'@5/1:6 COMMENT'# ok'@6/2:1 NEWLINE'\\n'@10/2:5 COMMENT'#'@11/3:1 EOF''@12/3:2",
        Case("D", "tok", "#{ a }\n#{ a") to
            "COMMENT'#{ a }'@0/1:1 NEWLINE'\\n'@6/1:7 ERROR'Unclosed metadata block: `#{ \u2026 }` must have a closing `}` on the same line'@7/2:1 EOF''@11/2:5",
        Case("D", "tok", "a !( b ) f!(g(\")\") h)") to
            "IDENTIFIER'a'@0/1:1 ERROR'Unexpected character '!' \u2014 unary '!' (logical NOT) is not supported. Use `.not {}` on a Bool value (e.g. `b.not {}`) or `bool::not { b = b }`.'@2/1:3 LPAREN'('@3/1:4 IDENTIFIER'b'@5/1:6 RPAREN')'@7/1:8 IDENTIFIER'f'@9/1:10 MACRO_INPUT'g(\")\") h'@12/1:13 EOF''@21/1:22",
        Case("D", "tok", "True False Some None Ok Err Trues Somex Nonee Truee") to
            "IDENTIFIER'True'@0/1:1 IDENTIFIER'False'@5/1:6 IDENTIFIER'Some'@11/1:12 IDENTIFIER'None'@16/1:17 IDENTIFIER'Ok'@21/1:22 IDENTIFIER'Err'@24/1:25 IDENTIFIER'Trues'@28/1:29 IDENTIFIER'Somex'@34/1:35 IDENTIFIER'Nonee'@40/1:41 IDENTIFIER'Truee'@46/1:47 EOF''@51/1:52",
        Case("D", "tok", "performs abilityx lets let_ _ __ a1 A1") to
            "IDENTIFIER'performs'@0/1:1 IDENTIFIER'abilityx'@9/1:10 IDENTIFIER'lets'@18/1:19 IDENTIFIER'let_'@23/1:24 PLACEHOLDER'_'@28/1:29 IDENTIFIER'__'@30/1:31 IDENTIFIER'a1'@33/1:34 IDENTIFIER'A1'@36/1:37 EOF''@38/1:39",
    )
}
