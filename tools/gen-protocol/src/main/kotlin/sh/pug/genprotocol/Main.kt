package sh.pug.genprotocol

import java.io.File
import kotlin.system.exitProcess
import org.json.JSONObject

/**
 * `gen-protocol <image.json> <protocol.json> <Requires.kt>`: copies the minor of each package protocol.json
 * names from the version table in a `buf build` JSON image of public/protocol/v1, then rewrites
 * protocol.json and the SDK's Requires.kt. `make protocol` runs it.
 */
fun main(args: Array<String>) {
    if (args.size != 3) {
        System.err.println("usage: gen-protocol <image.json> <protocol.json> <Requires.kt>")
        exitProcess(2)
    }
    val (image, protocolJson, requires) = args.map(::File)
    val protocol =
        try {
            resolveProtocol(readTable(JSONObject(image.readText())), JSONObject(protocolJson.readText()))
        } catch (e: ProtocolException) {
            System.err.println("gen-protocol: ${e.message}")
            exitProcess(1)
        }
    protocolJson.writeText(renderProtocolJson(protocol))
    requires.writeText(renderRequires(protocol))
    println("Wrote $protocolJson and $requires")
}
