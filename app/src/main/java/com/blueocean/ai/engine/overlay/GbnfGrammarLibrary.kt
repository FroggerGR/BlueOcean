package com.blueocean.ai.engine.overlay

/**
 * Layer 3 of the Model-Agnostic Cognitive Overlay:
 * Pre-compiled GBNF grammars passed to llama.cpp (`llama_sampler_init_grammar`) so ANY swappable
 * small model (1.7B-9B) emits 100% schema-valid routing JSON, tool calls, critic verdicts,
 * and Astra-style inline UI widgets.
 */
object GbnfGrammarLibrary {

    val ROUTER_JSON_GBNF: String = """
root   ::= "{" ws "\"intent\"" ws ":" ws intent "," ws "\"needs_thinking\"" ws ":" ws boolean "," ws "\"needs_search\"" ws ":" ws boolean "," ws "\"steps\"" ws ":" ws string-list ws "}"
intent ::= "\"chat\"" | "\"search\"" | "\"tool\"" | "\"memory\"" | "\"canvas\"" | "\"swarm\"" | "\"quick_write\""
boolean ::= "true" | "false"
string-list ::= "[" ws (string (ws "," ws string)*)? ws "]"
string ::= "\"" ([^"\\\x7F\x00-\x1F] | "\\" (["\\/bfnrt]))* "\""
ws ::= [ \t\n]*
""".trimIndent()

    val CRITIC_VERDICT_GBNF: String = """
root ::= "{" ws "\"verdict\"" ws ":" ws verdict "," ws "\"score\"" ws ":" ws score "," ws "\"flaw\"" ws ":" ws string ws "}"
verdict ::= "\"PASS\"" | "\"FIX\""
score ::= [1-5]
string ::= "\"" ([^"\\\x7F\x00-\x1F] | "\\" (["\\/bfnrt]))* "\""
ws ::= [ \t\n]*
""".trimIndent()

    /**
     * Dynamically constrains <tool_call> JSON to only the exact tool names enabled for the current turn.
     */
    fun buildToolCallGrammar(allowedToolNames: List<String>): String {
        val safeNames = allowedToolNames
            .map { it.trim().replace("\"", "") }
            .filter { it.isNotBlank() }
            .distinct()
        if (safeNames.isEmpty()) return ""
        val enumRule = safeNames.joinToString(" | ") { "\"\\\"$it\\\"\"" }
        return """
root ::= "<tool_call>" ws "{" ws "\"name\"" ws ":" ws tool-name "," ws "\"arguments\"" ws ":" ws object ws "}" ws "</tool_call>"
tool-name ::= $enumRule
object ::= "{" ws (pair (ws "," ws pair)*)? ws "}"
pair ::= string ws ":" ws value
value ::= string | number | boolean | "null"
string ::= "\"" ([^"\\\x7F\x00-\x1F] | "\\" (["\\/bfnrt]))* "\""
number ::= "-"? ([0-9] | [1-9] [0-9]*) ("." [0-9]+)?
boolean ::= "true" | "false"
ws ::= [ \t\n]*
""".trimIndent()
    }
}
