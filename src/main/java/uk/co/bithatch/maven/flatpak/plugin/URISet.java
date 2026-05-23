package uk.co.bithatch.maven.flatpak.plugin;

import org.apache.maven.model.FileSet;
import org.apache.maven.plugins.annotations.Parameter;

public class URISet {

	@Parameter(required = true)
	private String uri;

	@Parameter(required = true)
	private FileSet files;
	
	public URISet() {
		super();
	}

	public String getUri() {
		return uri;
	}

	public void setUri(String uri) {
		this.uri = uri;
	}

	public FileSet getFiles() {
		return files;
	}

	public void setFiles(FileSet files) {
		this.files = files;
	}

	@Override
	public String toString() {
		return "URISet [uri=" + uri + ", files=" + files + "]";
	}
	
}
