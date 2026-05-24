package uk.co.bithatch.maven.flatpak.plugin;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystemAlreadyExistsException;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.spi.FileSystemProvider;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;

import javax.inject.Inject;

import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.settings.Server;
import org.apache.maven.settings.crypto.DefaultSettingsDecryptionRequest;
import org.apache.maven.settings.crypto.SettingsDecrypter;
import org.apache.maven.settings.crypto.SettingsDecryptionResult;

import uk.co.bithatch.maven.flatpak.plugin.Sync.LogBackend;

@Mojo(threadSafe = true, name = "sync", defaultPhase = LifecyclePhase.DEPLOY, requiresProject = false)
public class SyncFlatpakMojo extends AbstractSyncMojo {
	
	@Inject
	private SettingsDecrypter settingsDecrypter;
	
	@Parameter
	private List<String> sources;

	@Parameter
	private String source;
	
	@Parameter
	private String target;
	
	/**
	 * The id of a server entry in Maven's settings.xml to use for credentials.
	 * If specified, the username and password from the server entry will be used
	 * for the target URI instead of embedding them in the URL.
	 */
	@Parameter
	private String serverId;
	
	@Parameter(defaultValue = "true")
	private boolean recursive = true;
	
	@Parameter(defaultValue = "true")
	private boolean preserveAttributes = true;
	
	@Parameter(defaultValue = "true")
	private boolean deleteRemoved = true;
	
	/**
	 * The checker strategy to use for determining if a file needs updating.
	 * <ul>
	 *   <li><code>lastModified</code> - Compare last modified times (default for local filesystems)</li>
	 *   <li><code>size</code> - Compare file sizes (default for ftp/ftps/sftp)</li>
	 *   <li><code>always</code> - Always copy every file</li>
	 * </ul>
	 * If not specified, the checker is chosen automatically based on the target scheme.
	 */
	@Parameter
	private String checker;

	@Override
	public void execute() throws MojoExecutionException, MojoFailureException {
		if(skip) {
			getLog().info("Skipping sync because skip is true");
			return;
		}
		
		Sync sync = new Sync(new LogBackend() {
			
			@Override
			public void log(String level, String message, Throwable e) {
				if(level.equals("INFO")) {
					getLog().info(message, e);
				} else if(level.equals("WARN")) {
					getLog().warn(message, e);
				} else if(level.equals("ERROR")) {
					getLog().error(message, e);
				}
			}
		});
		sync.recursive(recursive);
		sync.preserveAttributes(preserveAttributes);
		sync.deleteRemoved(deleteRemoved);
		sync.checker(resolveChecker());
		
		if(sources != null && !sources.isEmpty()) {
			for (int i = 0; i < sources.size(); i++)
				sync.addSource(toPath(sources.get(i))/* .toAbsolutePath() */);
		} else if (source != null) {
			sync.addSource(toPath(source)/* .toAbsolutePath() */);
		} else {
			getLog().warn("No source specified for sync");
			return;
		}
		sync.destination(toPath(target));
		try {
			sync.sync();
		} catch (IOException e) {
			throw new MojoExecutionException("Failed to sync files", e);
		}
	}

	/**
	 * Resolve the checker strategy based on configuration or auto-detect from the target scheme.
	 */
	private Sync.Checker resolveChecker() {
		if (checker != null && !checker.isEmpty()) {
			switch (checker.toLowerCase()) {
				case "size":
					getLog().info("Using file size checker");
					return new Sync.FileSizeChecker();
				case "always":
					getLog().info("Using always-copy checker");
					return new Sync.AlwaysCopyChecker();
			case "lastmodified":
			case "last-modified":
			case "last_modified":
					getLog().info("Using last modified time checker");
					return new Sync.LastModifiedChecker();
				default:
					getLog().warn("Unknown checker '" + checker + "', falling back to auto-detect");
			}
		}
		
		// Auto-detect based on target scheme
		if (target != null) {
			try {
				URI uri = URI.create(target);
				String scheme = uri.getScheme();
				if (scheme != null) {
					switch (scheme.toLowerCase()) {
						case "ftp":
						case "ftps":
						case "sftp":
						case "smb":
							getLog().info("Auto-selected file size checker for " + scheme + " target (last modified times not reliably supported)");
							return new Sync.FileSizeChecker();
					}
				}
			} catch (IllegalArgumentException e) {
				// Not a URI, use default
			}
		}
		
		return new Sync.LastModifiedChecker();
	}

	private Path toPath(String pathOrUri) throws MojoExecutionException {
		URI uri;
		try {
			uri = URI.create(pathOrUri);
		} catch (IllegalArgumentException e) {
			// Not a valid URI, treat as local path
			return Paths.get(pathOrUri);
		}
		
		if (uri.getScheme() != null && !uri.getScheme().equals("file") && uri.getScheme().length() > 1) {
			getLog().info("Resolving URI with scheme: " + uri.getScheme());
			
			// If a serverId is configured and the URI has no userInfo, inject credentials
			uri = applyServerCredentials(uri);
			
			ClassLoader pluginClassLoader = getClass().getClassLoader();
			Thread currentThread = Thread.currentThread();
			ClassLoader originalClassLoader = currentThread.getContextClassLoader();
			
			FileSystem fs;
			try {
				currentThread.setContextClassLoader(pluginClassLoader);
				
				// Build environment map with credentials if available
				Map<String, Object> env = buildEnvironment(uri);
				
				// Strip userInfo from URI before passing to FileSystem providers,
				// as some (e.g. ftp-fs) reject URIs with embedded credentials.
				// Credentials are passed via the environment map instead.
				URI fsUri = stripUserInfo(uri);
				
				// First try the standard approach
				try {
					fs = FileSystems.newFileSystem(fsUri, env, pluginClassLoader);
				} catch (FileSystemAlreadyExistsException e) {
					fs = FileSystems.getFileSystem(fsUri);
				} catch (java.nio.file.ProviderNotFoundException e) {
					// Some libraries (e.g. ftp-fs 4.0) only register their FileSystemProvider
					// via module-info.java "provides" directives, not META-INF/services.
					// Maven runs on the classpath, not the module path, so these providers
					// are invisible to ServiceLoader. Fall back to scanning the classloader
					// for FileSystemProvider subclasses via ServiceLoader, then manually
					// delegating to the matching provider.
					getLog().info("Provider not found via standard lookup, trying ServiceLoader with plugin classloader");
					
					FileSystemProvider provider = null;
					for (FileSystemProvider p : ServiceLoader.load(FileSystemProvider.class, pluginClassLoader)) {
						if (p.getScheme().equalsIgnoreCase(uri.getScheme())) {
							provider = p;
							break;
						}
					}
					
					if (provider == null) {
						// Last resort: try to find known provider classes by reflection
						provider = findProviderByReflection(uri.getScheme(), pluginClassLoader);
					}
					
					if (provider == null) {
						throw new MojoExecutionException(
							"No FileSystemProvider found for scheme '" + uri.getScheme() + "'. " +
							"The provider library may only use module-info.java registration " +
							"which doesn't work in Maven's classloader. Check the library version.");
					}
					
					fs = provider.newFileSystem(fsUri, env);
				}
			} catch (IOException e) {
				throw new MojoExecutionException("Failed to create FileSystem for URI: " + uri, e);
			} finally {
				currentThread.setContextClassLoader(originalClassLoader);
			}
			
			String path = uri.getPath();
			return fs.getPath(path != null ? path : "/");
		}
		
		return Paths.get(pathOrUri);
	}

	/**
	 * Look up a server in Maven's settings.xml and inject credentials into the URI
	 * if the URI doesn't already contain userInfo.
	 */
	private URI applyServerCredentials(URI uri) throws MojoExecutionException {
		if (uri.getUserInfo() != null) {
			// URI already has credentials embedded, use as-is
			return uri;
		}
		
		// Determine which server ID to use
		String id = serverId;
		if (id == null || id.isEmpty()) {
			// Fall back to using the hostname as the server ID
			id = uri.getHost();
		}
		
		if (id == null || id.isEmpty()) {
			return uri;
		}
		
		Server server = session.getSettings().getServer(id);
		if (server == null) {
			if (serverId != null && !serverId.isEmpty()) {
				getLog().warn("Server '" + serverId + "' not found in Maven settings.xml. " +
					"Will attempt to connect without credentials or use any embedded in the URI.");
			}
			return uri;
		}
		
		getLog().info("Using credentials from Maven settings.xml server '" + id + "'");
		
		// Decrypt the server credentials (handles encrypted passwords in settings.xml)
		server = decryptServer(server);
		
		String username = server.getUsername();
		String password = server.getPassword();
		
		if (username == null || username.isEmpty()) {
			return uri;
		}
		
		// Rebuild the URI with the credentials from settings.xml
		String userInfo = username;
		if (password != null && !password.isEmpty()) {
			userInfo += ":" + password;
		}
		
		try {
			return new URI(uri.getScheme(), userInfo, uri.getHost(), uri.getPort(),
					uri.getPath(), uri.getQuery(), uri.getFragment());
		} catch (URISyntaxException e) {
			throw new MojoExecutionException("Failed to construct URI with credentials", e);
		}
	}

	/**
	 * Decrypt server credentials using Maven's SettingsDecrypter.
	 * This handles passwords encrypted with "mvn --encrypt-password".
	 */
	private Server decryptServer(Server server) {
		if (settingsDecrypter == null) {
			return server;
		}
		DefaultSettingsDecryptionRequest request = new DefaultSettingsDecryptionRequest(server);
		SettingsDecryptionResult result = settingsDecrypter.decrypt(request);
		return result.getServer();
	}

	/**
	 * Strip userInfo (credentials) from a URI, so it can be passed to
	 * FileSystem providers that reject URIs with embedded credentials.
	 */
	private URI stripUserInfo(URI uri) throws MojoExecutionException {
		if (uri.getUserInfo() == null) {
			return uri;
		}
		try {
			return new URI(uri.getScheme(), null, uri.getHost(), uri.getPort(),
					uri.getPath(), uri.getQuery(), uri.getFragment());
		} catch (URISyntaxException e) {
			throw new MojoExecutionException("Failed to strip credentials from URI", e);
		}
	}

	/**
	 * Build an environment map for FileSystem creation. Some providers prefer
	 * credentials passed via the environment map rather than in the URI.
	 */
	private Map<String, Object> buildEnvironment(URI uri) {
		Map<String, Object> env = new HashMap<>();
		String userInfo = uri.getUserInfo();
		if (userInfo != null) {
			int colon = userInfo.indexOf(':');
			if (colon >= 0) {
				env.put("username", userInfo.substring(0, colon));
				env.put("password", userInfo.substring(colon + 1).toCharArray());
			} else {
				env.put("username", userInfo);
			}
		}
		return env;
	}

	private static final String[][] KNOWN_PROVIDERS = {
		{ "ftp", "com.github.robtimus.filesystems.ftp.FTPFileSystemProvider" },
		{ "ftps", "com.github.robtimus.filesystems.ftp.FTPSFileSystemProvider" },
		{ "sftp", "com.github.robtimus.filesystems.sftp.SFTPFileSystemProvider" },
		{ "smb", "com.github.robtimus.filesystems.smb.SMBFileSystemProvider" },
		{ "s3", "software.amazon.nio.spi.s3.S3FileSystemProvider" },
	};

	private FileSystemProvider findProviderByReflection(String scheme, ClassLoader classLoader) {
		for (String[] entry : KNOWN_PROVIDERS) {
			if (entry[0].equalsIgnoreCase(scheme)) {
				try {
					Class<?> clazz = classLoader.loadClass(entry[1]);
					getLog().info("Found provider class " + entry[1] + " via reflection");
					return (FileSystemProvider) clazz.getDeclaredConstructor().newInstance();
				} catch (Exception e) {
					getLog().debug("Could not load provider class " + entry[1] + ": " + e);
				}
			}
		}
		return null;
	}
}
