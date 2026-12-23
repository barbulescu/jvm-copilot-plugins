#!/usr/bin/env kotlin
// Checks that the marketplace catalog, plugin manifests and skills agree: kotlin scripts/validate.main.kts
@file:DependsOn("com.fasterxml.jackson.core:jackson-databind:2.23.1")

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.io.File
import kotlin.system.exitProcess

val root: File = __FILE__.canonicalFile.parentFile.parentFile
val mapper = ObjectMapper()
val nameFormat = Regex("[a-z0-9]+(-[a-z0-9]+)*")
val frontMatter = Regex("\\A---\n(.*?)\n---\n", RegexOption.DOT_MATCHES_ALL)
val field = Regex("^(\\w+):[ \t]*(.+)$", RegexOption.MULTILINE)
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
        val fields = frontMatter.find(text)
            ?.let { front -> field.findAll(front.groupValues[1]).associate { it.groupValues[1] to it.groupValues[2] } }
            .orEmpty()
        check(fields["name"] == skill.name, "$name: SKILL.md name must match its folder '${skill.name}'")
        check(length(fields["description"].orEmpty()) in 1..1024, "$name/${skill.name}: description must be 1-1024 characters")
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
