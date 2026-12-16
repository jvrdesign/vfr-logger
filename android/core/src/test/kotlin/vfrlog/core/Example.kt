package vfrlog.core

import java.io.File

/** tests/example.vfrvars (made-up variables), shared with the Python tests. */
object Example {
    fun bytes() = File(System.getProperty("vfrlog.vectors") ?: "../../tests/vectors.json").resolveSibling("example.vfrvars").readBytes()
    fun install() = RamVars.install(VarFile.parse(bytes()))
}
