package com.mobiinfer.demo.agent.extend

import java.io.File
import java.io.IOException

/** A plugin as it is on disk. */
class StoredPlugin(
    val name: String,
    /** The `plugin.json` text; it may not parse. */
    val manifest: String,
    /** The `main.js` text. */
    val source: String,
    val disabled: Boolean,
)

/**
 * The agent's plugins on disk, one folder each under [directory], apart from
 * the workspace so that an ordinary file write cannot install one:
 *
 *     plugins/<name>/plugin.json     what it says about itself
 *     plugins/<name>/main.js         its script
 *     plugins/<name>/disabled        an empty file, present while it is switched off
 *     plugins/<name>/versions/       earlier scripts, newest last, for undo
 */
class PluginStore(val directory: File) {

    /** Every plugin folder's name, sorted; a folder with neither file is left out. */
    fun names(): List<String> = directory.takeIf { it.isDirectory }
        ?.listFiles { file -> file.isDirectory && !file.name.startsWith(".") }
        ?.filter { it.resolve(SCRIPT).isFile || it.resolve(MANIFEST).isFile }
        ?.map { it.name }?.sorted().orEmpty()

    /** The plugin called [name], or null when there is none. */
    fun read(name: String): StoredPlugin? {
        val folder = folder(name) ?: return null
        val script = File(folder, SCRIPT)
        val manifest = File(folder, MANIFEST)
        if (!script.isFile && !manifest.isFile) return null
        return StoredPlugin(
            name,
            manifest.takeIf { it.isFile }?.readText(Charsets.UTF_8).orEmpty(),
            script.takeIf { it.isFile }?.readText(Charsets.UTF_8).orEmpty(),
            File(folder, DISABLED).exists(),
        )
    }

    /** Writes a new plugin. Throws when one of that name exists; [PluginManifests] checks the name. */
    fun install(name: String, manifest: String, source: String) {
        PluginManifests.checkName(name)
        val existing = read(name)
        require(existing == null) { "There is a plugin named \"$name\" already; use update_plugin to change it" }
        val folder = folder(name, make = true) ?: throw IllegalArgumentException("\"$name\" is not a plugin folder name")
        replace(File(folder, SCRIPT), source)
        replace(File(folder, MANIFEST), manifest)
    }

    /**
     * Replaces the script of [name], keeping what was there as its latest
     * previous version. Returns false when there is no such plugin.
     */
    fun update(name: String, source: String): Boolean {
        val folder = folder(name)?.takeIf { it.resolve(SCRIPT).isFile } ?: return false
        keepVersion(folder, File(folder, SCRIPT).readText(Charsets.UTF_8))
        replace(File(folder, SCRIPT), source)
        return true
    }

    /** Replaces what the plugin says about itself; its script stays. */
    fun writeManifest(name: String, manifest: String) {
        val folder = folder(name)?.takeIf { it.resolve(SCRIPT).isFile } ?: return
        replace(File(folder, MANIFEST), manifest)
    }

    /** Switches a plugin off or on; it is not run again until it is back on and reloaded. */
    fun setDisabled(name: String, disabled: Boolean) {
        val marker = File(folder(name)?.takeIf { it.isDirectory } ?: return, DISABLED)
        if (disabled) marker.writeText("", Charsets.UTF_8) else marker.delete()
    }

    /**
     * Exchanges the script of [name] with its latest previous version, so that
     * calling this twice puts the newer one back. Returns false when there is
     * no such plugin or it was never changed.
     */
    fun undo(name: String): Boolean {
        val folder = folder(name)?.takeIf { it.resolve(SCRIPT).isFile } ?: return false
        val versions = versions(folder)
        val latest = versions.lastOrNull() ?: return false
        val current = File(folder, SCRIPT).readText(Charsets.UTF_8)
        replace(File(folder, SCRIPT), latest.readText(Charsets.UTF_8))
        replace(latest, current)
        return true
    }

    /** Removes a plugin and its folder. Returns false when there is none. */
    fun delete(name: String): Boolean {
        val target = folder(name)?.takeIf { it.isDirectory } ?: return false
        target.deleteRecursively()
        return !target.exists()
    }

    private fun folder(name: String, make: Boolean = false): File? {
        PluginManifests.checkName(name)
        val folder = File(directory, name)
        // A link inside the plugins folder must not lead out of it.
        if (!folder.canonicalPath.startsWith(directory.canonicalPath + File.separator)) {
            throw IllegalArgumentException("\"$name\" is not a plugin folder name")
        }
        if (make && !folder.isDirectory && !folder.mkdirs()) throw IOException("The folder for \"$name\" could not be made")
        return folder
    }

    private fun versions(folder: File): List<File> = File(folder, VERSIONS)
        .takeIf { it.isDirectory }?.listFiles { file -> file.isFile && file.name.endsWith(".js") }?.sortedBy { it.name }.orEmpty()

    private fun keepVersion(folder: File, source: String) {
        val versions = File(folder, VERSIONS)
        if (!versions.isDirectory && !versions.mkdirs()) throw IOException("The versions folder for \"${folder.name}\" could not be made")
        // Advance past the last saved stamp even on rapid updates or a clock rollback.
        // Older stores used <stamp>-<count>.js.
        val history = versions(folder)
        val last = history.lastOrNull()?.nameWithoutExtension?.substringBefore('-')?.toLongOrNull() ?: 0L
        val stamp = maxOf(System.currentTimeMillis(), last + 1).toString().padStart(16, '0')
        replace(File(versions, "$stamp.js"), source)
        history.dropLast(KEEP_VERSIONS - 1).forEach { it.delete() }
    }

    /** Written beside the file first, then moved into its place; what was there is gone only once the new text exists. */
    private fun replace(target: File, text: String) {
        val temp = File(target.parentFile, target.name + ".tmp")
        temp.writeText(text, Charsets.UTF_8)
        if (target.exists() && !target.delete()) throw IOException("${target.name} could not be replaced")
        if (!temp.renameTo(target)) {
            temp.delete()
            throw IOException("${target.name} could not be written")
        }
    }

    companion object {
        const val MANIFEST = "plugin.json"
        const val SCRIPT = "main.js"
        const val DISABLED = "disabled"
        const val VERSIONS = "versions"
        private const val KEEP_VERSIONS = 10
    }
}
