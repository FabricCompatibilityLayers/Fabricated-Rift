package io.github.fabriccompatibilitylayers.gradle;

import org.gradle.api.Plugin;
import org.gradle.api.Project;

/**
 * Adds a project-local maven repository holding MCP mappings in the layout Ploceus expects,
 * and the {@code mcpMappings} extension that generates them into it.
 *
 * @see McpMappingsExtension
 */
public class McpMappingsPlugin implements Plugin<Project> {
	@Override
	public void apply(Project project) {
		McpMappingsExtension extension = project.getExtensions().create(
				"mcpMappings", McpMappingsExtension.class,
				project.getLayout().getProjectDirectory().dir(".gradle/mcp-repo").getAsFile());

		project.getRepositories().maven(repo -> {
			repo.setName("Generated MCP");
			repo.setUrl(extension.getRepository());
			repo.metadataSources(sources -> sources.artifact());
			repo.content(content -> content.includeGroup("de.oceanlabs.mcp"));
		});
	}
}
