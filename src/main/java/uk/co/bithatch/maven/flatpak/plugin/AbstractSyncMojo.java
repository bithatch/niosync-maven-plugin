package uk.co.bithatch.maven.flatpak.plugin;

import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugins.annotations.Parameter;

public abstract class AbstractSyncMojo extends AbstractMojo {

	@Parameter(defaultValue = "false")
	protected boolean skip;

	@Parameter(defaultValue = "${session}", readonly = true, required = true)
	protected MavenSession session;

	public AbstractSyncMojo() {
		super();
	}


}