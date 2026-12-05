package io.github.fabriccompatibilitylayers.gradle;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import org.gradle.api.GradleException;

/**
 * Generates MCP mappings for Ploceus into a project-local maven repository.
 *
 * <p>Ploceus reads SRG names from a {@code de.oceanlabs.mcp:mcp:<mc>:srg} zip holding a joined.srg, which
 * Forge only published up to 1.12.2. From 1.13 on they ship as joined.tsrg inside MCPConfig,
 * so that is converted into the layout Ploceus expects.
 *
 * <p>Methods and fields MCP never named fall back to intermediary names under Ploceus, whereas this
 * code (written against Rift's and later Unimined's MCP setup) refers to them by SRG name. The MCP
 * export is therefore republished as the {@code <build>-srg} build, mapping every SRG name it lacks to itself.
 */
public class McpMappingsExtension {
	private static final String FORGE_MAVEN = "https://maven.minecraftforge.net/de/oceanlabs/mcp/";

	private final File repository;

	public McpMappingsExtension(File repository) {
		this.repository = repository;
	}

	public File getRepository() {
		return repository;
	}

	/**
	 * Generates the mappings, unless they already are, and returns the MCP build to pass to
	 * {@code ploceus.mcpMappings(channel, build)}.
	 */
	public String generate(String minecraftVersion, String channel, String build) {
		try {
			generate0(minecraftVersion, channel, build);
		} catch (IOException e) {
			throw new UncheckedIOException("Could not generate MCP mappings " + channel + "-" + build + " for " + minecraftVersion, e);
		}

		return build + "-srg";
	}

	private void generate0(String mc, String channel, String build) throws IOException {
		File srgTarget = new File(repository, "de/oceanlabs/mcp/mcp/" + mc + "/mcp-" + mc + "-srg.zip");
		File mcpTarget = new File(repository, "de/oceanlabs/mcp/mcp_" + channel + "/" + build + "-srg-" + mc
				+ "/mcp_" + channel + "-" + build + "-srg-" + mc + ".zip");
		if (srgTarget.exists() && mcpTarget.exists()) return;

		File temp = new File(repository, "tmp");
		File mcpConfig = new File(temp, "mcp_config-" + mc + ".zip");
		File mcpExport = new File(temp, "mcp_" + channel + "-" + build + "-" + mc + ".zip");
		// Downloaded directly: resolving through Gradle here would lock the project's
		// repositories before Loom has finished adding its own
		download("mcp_config/" + mc + "/mcp_config-" + mc + ".zip", mcpConfig);
		download("mcp_" + channel + "/" + build + "-" + mc + "/mcp_" + channel + "-" + build + "-" + mc + ".zip", mcpExport);

		StringBuilder srg = new StringBuilder();
		Set<String> srgMethods = new LinkedHashSet<>();
		Set<String> srgFields = new LinkedHashSet<>();

		try (ZipFile zip = new ZipFile(mcpConfig)) {
			ZipEntry tsrg = zip.getEntry("config/joined.tsrg");
			if (tsrg == null) throw new GradleException("No config/joined.tsrg in " + mcpConfig);

			try (BufferedReader reader = new BufferedReader(new InputStreamReader(zip.getInputStream(tsrg), StandardCharsets.UTF_8))) {
				String obfClass = null, srgClass = null;

				for (String line; (line = reader.readLine()) != null; ) {
					if (line.trim().isEmpty()) continue;

					String[] parts = line.trim().split("\\s+");
					if (!line.startsWith("\t")) {
						obfClass = parts[0];
						srgClass = parts[1];
						srg.append("CL: ").append(obfClass).append(' ').append(srgClass).append('\n');
					} else if (parts.length == 2) {
						srg.append("FD: ").append(obfClass).append('/').append(parts[0]).append(' ')
								.append(srgClass).append('/').append(parts[1]).append('\n');
						if (parts[1].startsWith("field_")) srgFields.add(parts[1]);
					} else if (parts.length == 3) {
						// Ploceus only reads the obfuscated descriptor, so it is repeated in place of the SRG one
						srg.append("MD: ").append(obfClass).append('/').append(parts[0]).append(' ').append(parts[1]).append(' ')
								.append(srgClass).append('/').append(parts[2]).append(' ').append(parts[1]).append('\n');
						if (parts[2].startsWith("func_")) srgMethods.add(parts[2]);
					} else {
						throw new GradleException("Unexpected line in joined.tsrg: " + line);
					}
				}
			}
		}

		Map<String, String> csvs = new LinkedHashMap<>();
		try (ZipFile zip = new ZipFile(mcpExport)) {
			for (String name : new String[] {"fields.csv", "methods.csv", "params.csv"}) {
				ZipEntry entry = zip.getEntry(name);
				if (entry == null) throw new GradleException("No " + name + " in " + mcpExport);
				csvs.put(name, readString(zip.getInputStream(entry)));
			}
		}
		csvs.put("fields.csv", withFallbacks(csvs.get("fields.csv"), srgFields));
		csvs.put("methods.csv", withFallbacks(csvs.get("methods.csv"), srgMethods));

		Map<String, String> srgZip = new LinkedHashMap<>();
		srgZip.put("joined.srg", srg.toString());
		writeZip(srgTarget, srgZip);
		writeZip(mcpTarget, csvs);
		deleteRecursively(temp);
	}

	private static String withFallbacks(String csv, Set<String> srgNames) {
		Set<String> named = new HashSet<>();
		String[] lines = csv.split("\r?\n");
		for (int i = 1; i < lines.length; i++) {
			int comma = lines[i].indexOf(',');
			named.add(comma < 0 ? lines[i] : lines[i].substring(0, comma));
		}

		StringBuilder out = new StringBuilder(csv);
		if (!csv.endsWith("\n")) out.append('\n');
		for (String name : srgNames) {
			if (!named.contains(name)) out.append(name).append(',').append(name).append(",2,\n");
		}
		return out.toString();
	}

	private static void download(String path, File target) throws IOException {
		target.getParentFile().mkdirs();
		try (InputStream in = URI.create(FORGE_MAVEN + path).toURL().openStream()) {
			Files.copy(in, target.toPath(), StandardCopyOption.REPLACE_EXISTING);
		}
	}

	private static void writeZip(File target, Map<String, String> entries) throws IOException {
		target.getParentFile().mkdirs();
		File temp = new File(target.getParentFile(), target.getName() + ".tmp");

		try (OutputStream file = Files.newOutputStream(temp.toPath()); ZipOutputStream out = new ZipOutputStream(file)) {
			for (Map.Entry<String, String> entry : entries.entrySet()) {
				out.putNextEntry(new ZipEntry(entry.getKey()));
				out.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
				out.closeEntry();
			}
		}

		Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
	}

	private static String readString(InputStream in) throws IOException {
		try (InputStream stream = in) {
			return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
		}
	}

	private static void deleteRecursively(File file) {
		File[] children = file.listFiles();
		if (children != null) {
			for (File child : children) deleteRecursively(child);
		}
		file.delete();
	}
}
