#!/usr/bin/env kotlin
// Checks that the marketplace catalog, plugin manifests and skills agree: kotlin scripts/validate.main.kts
@file:DependsOn("com.fasterxml.jackson.core:jackson-databind:2.23.1")
@file:DependsOn("com.fasterxml.jackson.dataformat:jackson-dataformat-yaml:2.23.1")

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper
import java.io.File
import kotlin.system.exitProcess

val root: File = __FILE__.canonicalFile.parentFile.parentFile
val mapper = ObjectMapper()
// A strict YAML parser, as the clients that load the skills use: a plain value with ": " in it is an error.
val yaml = YAMLMapper()
val nameFormat = Regex("[a-z0-9]+(-[a-z0-9]+)*")
val frontMatter = Regex("\\A---\n(.*?)\n---\n", RegexOption.DOT_MATCHES_ALL)
val errors = mutableListOf<String>()

fun check(ok: Boolean, message: String) {
    if (!ok) errors += message
}

fun validName(name: JsonNode?): Boolean = name != null && name.isTextual && name.asText().length <= 64 && nameFormat.matches(name.asText())

fun length(text: String): Int = text.codePointCount(0, text.length)

fun directories(parent: File): List<File> = parent.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }.orEmpty()

val catalog = mapper.readTree(File(root, ".github/plugin/marketplace.json"))
check(validName(catalog.get("name")), "marketplace: invalid name")
check(catalog.path("owner").path("name").asText().isNotEmpty(), "marketplace: owner.name is missing")

val plugins = catalog.path("plugins").toList()
val names = plugins.map { it.path("name").asText() }
check(names.size == names.toSet().size, "marketplace: duplicate plugin names")

val listed = mutableSetOf<File>()
for (entry in plugins) {
    val name = entry.path("name").asText()
    check(validName(entry.get("name")), "$name: invalid name")
    check(length(entry.path("description").asText()) in 1..1024, "$name: description must be 1-1024 characters")
    val source = entry.get("source")
    if (source == null || !source.isTextual) {
        errors += "$name: source must be a path in this repository"
        continue
    }
    val plugin = File(root, source.asText()).canonicalFile
    listed += plugin
    val manifestFile = File(plugin, "plugin.json")
    if (!manifestFile.isFile) {
        errors += "$name: ${source.asText()}/plugin.json is missing"
        continue
    }
    val manifest = mapper.readTree(manifestFile)
    for (key in listOf("name", "version", "description")) {
        check(manifest.get(key) == entry.get(key), "$name: $key differs between marketplace.json and plugin.json")
    }
    val skills = directories(File(plugin, "skills"))
    check(skills.isNotEmpty(), "$name: no skills found")
    for (skill in skills) {
        val skillFile = File(skill, "SKILL.md")
        val text = if (skillFile.isFile) skillFile.readText() else ""
        val front = frontMatter.find(text)?.groupValues?.get(1)
        val fields = try {
            front?.let { yaml.readTree(it) }
        } catch (e: Exception) {
            errors += "$name/${skill.name}: SKILL.md front matter is not valid YAML: ${e.message?.lineSequence()?.first()}"
            null
        }
        check(front != null, "$name/${skill.name}: SKILL.md has no front matter")
        if (fields != null) {
            check(fields.path("name").asText() == skill.name, "$name: SKILL.md name must match its folder '${skill.name}'")
            val description = fields.path("description")
            check(description.isTextual && length(description.asText()) in 1..1024, "$name/${skill.name}: description must be 1-1024 characters")
        }
        // A reference that SKILL.md does not name is never read.
        File(skill, "references").listFiles()?.filter { it.isFile }?.sortedBy { it.name }?.forEach { reference ->
            check("references/${reference.name}" in text, "$name/${skill.name}: SKILL.md never names references/${reference.name}")
        }
    }
}

for (folder in directories(File(root, "plugins"))) {
    check(folder.canonicalFile in listed, "plugins/${folder.name} is not listed in marketplace.json")
}

if (errors.isNotEmpty()) {
    System.err.println(errors.joinToString("\n"))
    exitProcess(1)
}
println("OK: ${names.size} plugins")
