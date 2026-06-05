package uk.co.bithatch.maven.flatpak.plugin;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class Sync {
	
	public interface LogBackend {
		default void info(String message) {
			log("INFO", message, null);
		}
		
		default void warning(String message) {
			log("WARNING", message, null);
		}
		
		default void warning(String message, Throwable e) {
			log("WARNING", message, e);
		}
		
		void log(String level, String message, Throwable e);
	}

	public enum Result {
		SKIP, UPDATE, ABORT
	}
	
	public interface Completor {
		void complete(Path sourceRoot, Path destination);
		
		default void completeRoot(Path sourceRoot, Path destinationRoot) {
			complete(sourceRoot, destinationRoot);
		}
	}

	public interface Checker {
		Result check(LogBackend log, Path incoming, Path existing) throws IOException;

		void tag(LogBackend log, Result result, Path file, Path existing) throws IOException;
	}
	
	public static class AlwaysCopyChecker implements Checker {
		@Override
		public Result check(LogBackend log, Path incoming, Path existing) throws IOException {
			return Result.UPDATE;
		}

		@Override
		public void tag(LogBackend log, Result result, Path file, Path existing) throws IOException {
		}
		
	}

	public static class FileSizeChecker implements Checker {
		@Override
		public Result check(LogBackend log, Path incoming, Path existing) throws IOException {
			if (!Files.exists(existing)) {
				log.info(String.format("%s doesn't exist, so updating from incoming %s", existing, incoming));
				return Result.UPDATE;
			}
			if (!Files.exists(incoming)) {
				log.warning(String.format("%s doesn't exist at all, so skipping %s", incoming, existing));
				return Result.SKIP;
			}
			long sizeIncoming = Files.size(incoming);
			long sizeExisting = Files.size(existing);
			if (sizeIncoming != sizeExisting) {
				log.info(String.format("Size differs: incoming %s (%d) vs existing %s (%d), updating",
						incoming, sizeIncoming, existing, sizeExisting));
				return Result.UPDATE;
			}
			log.info(String.format("Size identical for %s and %s (%d bytes), skipping",
					incoming, existing, sizeIncoming));
			return Result.SKIP;
		}

		@Override
		public void tag(LogBackend log, Result result, Path file, Path existing) throws IOException {
			// Nothing to tag for size-based checking
		}
	}

	public static class LastModifiedChecker implements Checker {
		@Override
		public Result check(LogBackend log, Path incoming, Path existing) throws IOException {
			if (!Files.exists(existing)) {
				log.info(String.format("%s doesn't exist, so updating from incoming %s", existing, incoming));
				return Result.UPDATE;
			}
			else {
				boolean incomingExists = Files.exists(incoming);
				if(!incomingExists) {
					log.warning(String.format("%s doesn't exist at all, so skipping %s", incoming, existing));
					return Result.SKIP;
				}
				long m1 = 0;
				try {
					m1 = incomingExists ? Files.getLastModifiedTime(incoming).toMillis() : 0;
				}
				catch(Exception e) {
					log.warning("Exception checking local file. Assuming doesn't exist.", e);
				}
				long m2 = Files.getLastModifiedTime(existing).toMillis();
				if(m1 > m2) {
					log.info(String.format("The incoming %s is newer than the existing %s, updating", incoming, existing));
					return Result.UPDATE;
				}
				else {
					log.info(String.format("The existing %s is newer or identical to %s, skipping", existing, incoming));
					return Result.SKIP;
				}
			}
		}

		@Override
		public void tag(LogBackend log, Result result, Path incoming, Path existing) throws IOException {
			long tm = incoming == null || !Files.exists(incoming) ? System.currentTimeMillis() : Files.getLastModifiedTime(incoming).toMillis();
			log.info(String.format("Setting last modified of %s to %s from %s", existing, tm, incoming));
			Files.setLastModifiedTime(existing, FileTime.fromMillis(tm));
		}
	}

	public static class InvertedLastModifiedChecker implements Checker {
		@Override
		public Result check(LogBackend log, Path incoming, Path existing) throws IOException {
			if (!Files.exists(existing)) {
				log.info(String.format("%s doesn't exist, so updating from incoming %s", existing, incoming));
				return Result.UPDATE;
			}
			else {
				boolean incomingExists = Files.exists(incoming);
				if(!incomingExists) {
					log.warning(String.format("%s doesn't exist at all, so skipping %s", incoming, existing));
					return Result.SKIP;
				}
				long m1 = 0;
				try {
					m1 = incomingExists ? Files.getLastModifiedTime(incoming).toMillis() : 0;
				}
				catch(Exception e) {
					log.warning("Exception checking local file. Assuming doesn't exist.", e);
				}
				long m2 = Files.getLastModifiedTime(existing).toMillis();
				if(m1 < m2) {
					log.info(String.format("The incoming %s is older  than the existing %s, updating", incoming, existing));
					return Result.UPDATE;
				}
				else {
					log.info(String.format("The existing %s is older or identical to %s, skipping", existing, incoming));
					return Result.SKIP;
				}
			}
		}

		@Override
		public void tag(LogBackend log, Result result, Path incoming, Path existing) throws IOException {
			long tm = existing == null || !Files.exists(existing) ? System.currentTimeMillis() : Files.getLastModifiedTime(existing).toMillis();
			log.info(String.format("Setting last modified of %s to %s from %s", incoming, tm, existing));
			Files.setLastModifiedTime(incoming, FileTime.fromMillis(tm));
		}
	}

	private List<Path> sources = new ArrayList<>();
	private Path destination;
	private boolean recursive = true;
	private boolean preserveAttributes = true;
	private boolean deleteRemoved = true;
	private Checker checker = new LastModifiedChecker();
	private Completor completor;
	private final LogBackend log;

	public Sync(LogBackend log) {
		this.log = log;
	}

	public Sync(LogBackend log, Path destination, Path... sources) {
		this.log = log;
		
		sources(sources);
		destination(destination);
	}

	public Completor completor() {
		return completor;
	}

	public Sync completor(Completor decorator) {
		this.completor = decorator;
		return this;
	}

	public Sync sources(Path... sources) {
		this.sources.clear();
		this.sources.addAll(Arrays.asList(sources));
		return this;
	}

	public Sync addSource(Path source) {
		sources.add(source);
		return this;
	}

	public List<Path> sources() {
		return sources;
	}

	public Sync destination(Path destination) {
		this.destination = destination;
		return this;
	}

	public Path destination() {
		return destination;
	}
	
	public Sync deleteRemoved(boolean deleteRemoved) {
		this.deleteRemoved = deleteRemoved;
		return this;
	}
	
	public boolean deleteRemoved() {
		return deleteRemoved;
	}

	public Sync recursive(boolean recursive) {
		this.recursive = recursive;
		return this;
	}

	public boolean recursive() {
		return recursive;
	}

	public Sync preserveAttributes(boolean preserveAttributes) {
		this.preserveAttributes = preserveAttributes;
		return this;
	}

	public boolean preserveAttributes() {
		return preserveAttributes;
	}

	public Checker checker() {
		return checker;
	}

	public Sync checker(Checker checker) {
		this.checker = checker;
		return this;
	}

	public void sync() throws IOException {
		log.info(String.format("Syncing %s to %s", sources, Util.safeUri(destination.toUri())));
		/*
		 * If the destination doesn't exist, then only allow the copy if the
		 * parent of the destination exists and we are copying a single file
		 */
		if (!Files.exists(destination)) {
			if (destination.getParent() == null || !Files.exists(destination.getParent())
					|| !Files.isDirectory(destination.getParent()) || sources.size() > 1)
				throw new FileNotFoundException("Destination doesn't exist: " + destination);
			 else
				 log.info(String.format("Destination %s doesn't exist but parent directory does, so allowing sync", destination));
		}
		for (Path f : sources) {
			sync(f, destination, 0);
			if(completor != null)
				completor.completeRoot(f, destination);
		}
	}

	protected void sync(Path from, Path to, int depth) throws IOException {
		
		log.info(String.format("Syncing %s to %s", from, to));
		
		if (Files.isDirectory(from)) {
			
			log.info(String.format("%s is a directory", from));
			
			if (depth > 0 && !recursive) {
				log.info(String.format("Not recursing into %s as recursive is false", from));
				return;
			}
			if (Files.isDirectory(to)
					|| (to.getParent() != null && Files.exists(to.getParent()) && Files.isDirectory(to.getParent()))) {
				
				log.info(String.format("%s is a directory, syncing contents", from));
				
				List<Path> exist = new LinkedList<>();
				if(deleteRemoved && Files.exists(to)) {
					exist.addAll(Files.list(to).collect(Collectors.toList()));
				}
				
				if(!Files.exists(to))
					Files.createDirectories(to);
				
				try(DirectoryStream<Path> stream = Files.newDirectoryStream(from)) {
					for (Path c : stream) {
						Path target = to.resolve(c.getFileName().toString());
						sync(c, target, depth + 1);
						exist.remove(target);
					}
				}
				
				for(Path c : exist) {
					log.info(String.format("Removing %s as it was removed from the source directory %s", c, to));
					deleteAll(c);
				}
			} else if (isFile(to)) {
				throw new IOException(String.format("Could not synchronize %s. Target file %s is a file", from, to));
			} else {
				throw new IOException(String.format("Could not synchronize %s. Target file %s is imaginary", from, to));
			}
		} else if (isFile(from)) {
			if (Files.isDirectory(to)) {
				syncFile(from, to.resolve(from.getFileName().toString()));
			} else if (isFile(to)
					|| (to.getParent() != null && Files.exists(to.getParent()) && Files.isDirectory(to.getParent()))) {
				syncFile(from, to);
			} else {
				throw new IOException(String.format("Could not synchronize %s. Target file %s is imaginary", from, to));
			}
		} else
			throw new IOException(String.format("Source file %s is imaginary", from));
	}
	
	protected static boolean isFile(Path path) {
		return Files.isRegularFile(path) || Files.isSymbolicLink(path);
	}
	
	protected static void deleteAll(Path path) throws IOException {
		try (Stream<Path> walk = Files.walk(path)) {
			walk.sorted(Comparator.reverseOrder()).forEach(p -> {
				try {
					Files.delete(p);
				} catch (IOException e) {
					throw new RuntimeException(e);
				}
			});
		} 
		catch(RuntimeException ioe) {
			if(ioe.getCause() instanceof IOException)
				throw (IOException)ioe.getCause() ;
			 else
				 throw ioe;
		}
	}

	protected void syncFile(Path from, Path to) throws IOException {
		Result result = Result.UPDATE;
		if (checker != null) {
			result = checker.check(log, from, to);
			if (result == Result.ABORT)
				throw new IOException("Synchronize aborted.");
		}
		if (result == Result.SKIP)
			log.info(String.format("Skipping %s to %s", from, to));
		else {
			log.info(String.format("Copying %s to %s", from, to));
			if(preserveAttributes)
				Files.copy(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
			else
				Files.copy(from, to, StandardCopyOption.REPLACE_EXISTING);
			if (checker != null)
				checker.tag(log, result, from, to);
			if(completor != null) {
				completor.complete(from, to);
			}
			log.info(String.format("Copied %s to %s", from, to));
		}
	}

	public static void main(String[] args) throws Exception {
		if (args.length < 2)
			throw new IllegalArgumentException("Expects at least a source URI and a target URI.");
		Sync sync = new Sync(new LogBackend() {
			@Override
			public void log(String level, String message, Throwable e) {
				System.out.println(level + ": " + message);
				if (e != null) {
					System.out.println(level + ": " + e.getMessage());
					e.printStackTrace(System.out);
				}
			}
		});
		int i;
		for (i = 0; i < args.length - 1; i++)
			sync.addSource(Paths.get(args[i]));
		sync.destination(Paths.get(args[i]));
		sync.sync();
	}
}