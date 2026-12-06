package net.nhiroki.bluesquarespeedometer

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile

class ImuArchiveTest {
    @Test fun preservesAsynchronousRawTimestampsAndAllFiles() {
        val root=Files.createTempDirectory("imu-export-test").toFile()
        try {
            val experiment=File(root,"experiment").apply { mkdirs() }
            val contents=mapOf(
                "metadata.json" to "{\"state\":\"stopped\"}",
                "raw_1.csv" to "timestamp_ns,v0\n1000000,1.0\n11000000,2.0\n",
                "raw_4.csv" to "timestamp_ns,v0\n2000000,0.1\n14000000,0.2\n",
                "derived.csv" to "timestamp_ns,valid\n14000000,false\n",
                "events.csv" to "timestamp_ns,label\n3000000,test\n")
            contents.forEach { (name,text)->File(experiment,name).writeText(text) }
            val target=File(root,"experiment.zip")
            ImuArchive.pack(experiment,target)
            ZipFile(target).use { zip ->
                assertEquals(contents.keys,zip.entries().asSequence().map { it.name }.toSet())
                contents.forEach { (name,text)->assertEquals(text,zip.getInputStream(zip.getEntry(name)).bufferedReader().use { it.readText() }) }
            }
        } finally { root.deleteRecursively() }
    }
    @Test(expected=IllegalArgumentException::class)
    fun rejectsIncompleteExperimentWithoutMetadata() {
        val root=Files.createTempDirectory("imu-empty-test").toFile()
        try { ImuArchive.pack(root,File(root,"output.zip")) }
        finally { root.deleteRecursively() }
    }
}
