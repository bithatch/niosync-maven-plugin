package uk.co.bithatch.maven.flatpak.plugin;

import java.net.URI;
import java.net.URISyntaxException;

public class Util {

	static URI safeUri(URI uri) {
		try {
			return new URI(uri.getScheme(), null, uri.getHost(), uri.getPort(), uri.getPath(), uri.getQuery(), uri.getFragment());
		} catch (URISyntaxException e) {
			throw new IllegalArgumentException(e);
		}
	}
}
