package automateflow.cli

import automateflow.Flo
import automateflow.FloJson
import automateflow.model.*
import kotlinx.serialization.json.Json
import java.io.File
import kotlin.system.exitProcess

private val json = Json { prettyPrint = true }

/**
 * flo dump FILE.flo     print a readable JSON view
 * flo check FILE.flo... parse and verify a byte-exact round trip
 * flo demo OUT.flo      write a small flow built in code
 */
fun main(args: Array<String>) {
    if (args.size == 2 && args[0] == "demo") {
        File(args[1]).writeBytes(Flo.write(demoFlow()))
        println("wrote ${args[1]}")
        return
    }
    if (args.size < 2 || args[0] !in setOf("dump", "check")) {
        System.err.println("usage: flo dump FILE.flo | flo check FILE.flo...")
        exitProcess(2)
    }
    var failed = false
    for (path in args.drop(1)) {
        val bytes = File(path).readBytes()
        try {
            val flow = Flo.read(bytes)
            if (args[0] == "dump") {
                println(json.encodeToString(FloJson.toJson(flow)))
            } else {
                val same = Flo.write(flow).contentEquals(bytes)
                println("${if (same) "OK  " else "DIFF"} $path: v${flow.version}, ${flow.statements.size} blocks")
                if (!same) failed = true
            }
        } catch (e: Exception) {
            println("FAIL $path: ${e.message}")
            failed = true
        }
    }
    if (failed) exitProcess(1)
}

/** Flow Beginning -> Toast Show "Built by automate-flow: 1 + 2 * 3 = {1 + 2 * 3}, upper: {upperCase("ok")}". */
fun demoFlow(): Flow {
    val flow = Flow()
    val begin = flow.add(Block.create("FlowBeginning", x = 0, y = 0))
    val toast = flow.add(Block.create("ToastShow", x = 0, y = 4))
    begin["onComplete"] = toast
    val sum = BinaryExpr(BinaryOperator.ADD, NumberLiteral(1), BinaryExpr(BinaryOperator.MUL, NumberLiteral(2), NumberLiteral(3)))
    toast["message"] = StringTemplate(
        mutableListOf("Built by automate-flow: 1 + 2 * 3 = ", ", upper: ", ""),
        mutableListOf(sum, FunctionCall.of("upperCase", StringLiteral("ok"))),
    )
    return flow
}
