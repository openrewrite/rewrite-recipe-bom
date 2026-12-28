import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.ConfigurationContainer
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.dsl.DependencyHandler
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.w3c.dom.Element
import java.time.LocalDate
import javax.inject.Inject
import javax.xml.parsers.DocumentBuilderFactory

/// Writes the dependencies between the GitHub repositories behind the modules in this BOM as a
/// `dependencies.svg` in build order, and as an `index.html` that traces the dependencies of a repository on hover.
abstract class DependencyGraph : DefaultTask() {

    companion object {
        private val GITHUB_REPOSITORY = Regex("github\\.com/([^/]+/[^/.]+)")

        /// The Gradle plugin publication names no GitHub repository in its POM
        private val REPOSITORY_OVERRIDES = mapOf("org.openrewrite:plugin" to "openrewrite/rewrite-gradle-plugin")

        /// Build time dependencies that no published POM expresses
        private val ADDITIONAL_DEPENDENCIES = mapOf(
            "openrewrite/rewrite-gradle-plugin" to setOf("openrewrite/rewrite-polyglot"),
            "openrewrite/rewrite-templating" to setOf("openrewrite/rewrite"),
        )
    }

    @get:Inject
    abstract val configurations: ConfigurationContainer

    @get:Inject
    abstract val dependencyHandler: DependencyHandler

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    private val documentBuilderFactory = DocumentBuilderFactory.newInstance()

    @TaskAction
    fun generate() {
        val api = configurations.getByName("api").dependencies.map { "${it.group}:${it.name}:latest.release" }
        val components = detachedConfiguration(api).incoming.resolutionResult.allComponents
            .filter { tracked(it) }
        val poms = poms(components)
        val repositoryByModule = poms.mapValues { (module, pom) -> repository(module, pom) }
        val licenses = poms.entries.groupBy({ repositoryByModule.getValue(it.key) }, { license(it.key, it.value) })
            .mapValues { (_, licenses) -> licenses.toSortedSet() }
        val descriptions = poms.entries.groupBy({ repositoryByModule.getValue(it.key) }, { text(it.value, "description") })
            .mapValues { (_, descriptions) -> descriptions.firstNotNullOfOrNull { it } ?: "" }
        val versions = components.groupBy({ repositoryByModule.getValue(module(it)) }, { it.moduleVersion!!.version })
            .mapValues { (_, versions) -> versions.toSortedSet() }
        val bomRepositories = api.map { repositoryByModule.getValue(it.substringBeforeLast(':')) }.toSet()

        val graph = bomRepositories.associateWithTo(sortedMapOf()) { sortedSetOf<String>() }
        for (component in components) {
            val repository = repositoryByModule.getValue(module(component))
            graph[repository]?.addAll(component.dependencies
                .filterIsInstance<ResolvedDependencyResult>()
                .filterNot { it.isConstraint }
                .map { it.selected }
                .filter { tracked(it) }
                .map { repositoryByModule.getValue(module(it)) }
                .filter { it != repository && it in bomRepositories })
        }
        ADDITIONAL_DEPENDENCIES.forEach { (repository, dependencies) -> graph[repository]?.addAll(dependencies) }
        removeTransitiveDependencies(graph)

        val rounds = rounds(graph).map { round ->
            round.map {
                Repository(it, descriptions.getValue(it), versions.getValue(it), licenses.getValue(it), graph.getValue(it))
            }.sortedBy { it.name }
        }
        val svg = CommitGraph(rounds).svg()
        val directory = outputDirectory.get().asFile
        directory.resolve("dependencies.svg").writeText(svg)
        directory.resolve("index.html").writeText(html(svg))
        logger.lifecycle("Wrote ${graph.size} repositories in ${rounds.size} build rounds to $directory")
    }

    /// Keeps only the nearest dependencies, so the graph stays legible; the build rounds are the same either way.
    private fun removeTransitiveDependencies(graph: Map<String, MutableSet<String>>) {
        val reachable = mutableMapOf<String, Set<String>>()
        fun reachableFrom(repository: String): Set<String> = reachable.getOrPut(repository) {
            graph.getValue(repository).flatMapTo(mutableSetOf()) { setOf(it) + reachableFrom(it) }
        }
        graph.values.forEach { dependencies ->
            dependencies.removeAll(dependencies.flatMapTo(mutableSetOf()) { reachableFrom(it) })
        }
    }

    private fun rounds(graph: Map<String, Set<String>>): List<List<String>> {
        val rounds = mutableMapOf<String, Int>()
        fun round(repository: String, path: List<String> = listOf()): Int = rounds.getOrPut(repository) {
            if (repository in path) {
                throw GradleException("Dependency cycle: ${(path + repository).joinToString(" -> ")}")
            }
            graph.getValue(repository).maxOfOrNull { round(it, path + repository) + 1 } ?: 0
        }
        return graph.keys.groupBy { round(it) }.toSortedMap().values.toList()
    }

    private fun html(svg: String) = """
        |<!doctype html>
        |<html lang="en">
        |<head>
        |<meta charset="utf-8">
        |<meta name="viewport" content="width=device-width, initial-scale=1">
        |<title>What's in rewrite-recipe-bom</title>
        |<style>
        |body { font-family: system-ui, sans-serif; margin: 2rem; line-height: 1.5; color: #1c1c1c; background: #fff; }
        |h1 { margin: 0; }
        |p { max-width: 50rem; }
        |a { color: inherit; }
        |.graph { overflow-x: auto; }
        |.graph svg { display: block; max-width: 100%; min-width: 60rem; height: auto; }
        |.repository, .dependency { transition: opacity .12s; }
        |.tracing .repository:not(.traced) { opacity: .25; }
        |.tracing .dependency:not(.traced) { opacity: .1; }
        |</style>
        |</head>
        |<body>
        |<h1>What's in rewrite-recipe-bom</h1>
        |<p>The repositories whose modules <a href="https://github.com/openrewrite/rewrite-recipe-bom">rewrite-recipe-bom</a>
        |manages, as of ${LocalDate.now()}. A line runs down from each repository to the ones that depend on it;
        |the repositories with the most dependents have their own color. Point at a repository to trace everything it needs and everything that needs it.</p>
        |<p>To build these repositories from source, go from top to bottom. Each round only depends on earlier rounds, so the repositories within a round can be built in any order.</p>
        |<div class="graph">
        |$svg</div>
        |<script>
        |const graph = document.querySelector('.graph');
        |const repositories = [...graph.querySelectorAll('.repository')];
        |const dependencies = [...graph.querySelectorAll('.dependency')];
        |function trace(id, from, to) {
        |  const ids = new Set([id]);
        |  const lines = new Set();
        |  for (const current of ids) {
        |    for (const line of dependencies.filter(line => line.dataset[from] === current)) {
        |      lines.add(line);
        |      ids.add(line.dataset[to]);
        |    }
        |  }
        |  return [ids, lines];
        |}
        |function highlight(event) {
        |  const id = event.target.closest('.repository')?.dataset.id;
        |  const [needs, needsLines] = trace(id, 'to', 'from');
        |  const [neededBy, neededByLines] = trace(id, 'from', 'to');
        |  graph.classList.toggle('tracing', id !== undefined);
        |  repositories.forEach(it => it.classList.toggle('traced', needs.has(it.dataset.id) || neededBy.has(it.dataset.id)));
        |  dependencies.forEach(it => it.classList.toggle('traced', needsLines.has(it) || neededByLines.has(it)));
        |}
        |graph.addEventListener('pointerover', highlight);
        |graph.addEventListener('focusin', highlight);
        |graph.addEventListener('pointerleave', () => graph.classList.remove('tracing'));
        |graph.addEventListener('focusout', () => graph.classList.remove('tracing'));
        |</script>
        |</body>
        |</html>
        |""".trimMargin()

    /// Reads every POM in a single resolution, rather than one round trip per module
    private fun poms(components: Collection<ResolvedComponentResult>): Map<String, Element> {
        val poms = detachedConfiguration(components.map { "${module(it)}:${it.moduleVersion!!.version}@pom" })
            .apply { isTransitive = false }
            .incoming.artifactView { isLenient = true }.artifacts
            .associate { artifact ->
                val id = artifact.id.componentIdentifier as ModuleComponentIdentifier
                "${id.group}:${id.module}" to documentBuilderFactory.newDocumentBuilder().parse(artifact.file).documentElement
            }
        return components.map { module(it) }.associateWith { poms[it] ?: throw GradleException("Could not read the POM of $it") }
    }

    private fun repository(module: String, pom: Element): String = REPOSITORY_OVERRIDES[module]
        ?: listOfNotNull(text(pom, "url"), child(pom, "scm")?.let { text(it, "url") })
            .firstNotNullOfOrNull { GITHUB_REPOSITORY.find(it)?.groupValues?.get(1) }
        ?: throw GradleException("The POM of $module names no GitHub repository; add it to REPOSITORY_OVERRIDES")

    private fun license(module: String, pom: Element): License {
        val name = child(pom, "licenses")?.let { child(it, "license") }?.let { text(it, "name") }
        return License.entries.firstOrNull { name != null && it.pomName in name }
            ?: throw GradleException("The POM of $module names an unexpected license: $name")
    }

    private fun module(component: ResolvedComponentResult) =
        component.moduleVersion!!.let { "${it.group}:${it.name}" }

    private fun tracked(component: ResolvedComponentResult) =
        component.moduleVersion?.group?.let { it == "org.openrewrite" || it.startsWith("org.openrewrite.") } == true

    private fun detachedConfiguration(modules: Collection<String>): Configuration = configurations
        .detachedConfiguration(*modules.map { dependencyHandler.create(it) }.toTypedArray())

    private fun child(parent: Element, tag: String): Element? =
        (0 until parent.childNodes.length)
            .map { parent.childNodes.item(it) }
            .filterIsInstance<Element>()
            .firstOrNull { it.tagName == tag }

    private fun text(parent: Element, tag: String): String? = child(parent, tag)?.textContent?.trim()
}
