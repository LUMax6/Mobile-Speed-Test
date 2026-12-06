package net.nhiroki.bluesquarespeedometer

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object ImuArchive {
    fun pack(directory: File, target: File) {
        require(File(directory,"metadata.json").isFile) { "实验缺少 metadata.json，请检查存储错误" }
        val temporary=File(target.parentFile,target.name+".tmp")
        try {
            ZipOutputStream(temporary.outputStream().buffered()).use { out ->
                directory.listFiles().orEmpty().filter { it.isFile && it.extension!="tmp" }.sortedBy { it.name }.forEach { file ->
                    out.putNextEntry(ZipEntry(file.name))
                    file.inputStream().use { it.copyTo(out) }
                    out.closeEntry()
                }
            }
            check(temporary.renameTo(target)) { "无法完成 ZIP" }
        } finally { temporary.delete() }
    }
}
