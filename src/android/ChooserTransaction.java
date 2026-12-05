package com.cyph.cordova;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Logger;
import java.util.function.BooleanSupplier;

/** Cache-only work never waits behind document-provider I/O. */
final class ChooserTransaction implements Closeable {
	static final ExecutorService HOUSEKEEPING = Executors.newSingleThreadExecutor(action -> {
		Thread thread = new Thread(action, "Chooser-cache");
		thread.setDaemon(true);
		return thread;
	});
	interface Operations {
		boolean move(File from, File to);
		boolean delete(File file);
	}
	static final Operations FILES = new Operations() {
		public boolean move(File from, File to) { return from.renameTo(to); }
		public boolean delete(File file) { return file.delete(); }
	};
	private static final Set<String> live = new HashSet<>();
	private static final Logger LOG = Logger.getLogger("Chooser");
	private static final class Entry {
		final String id;
		boolean promoting;
		Entry(String id, boolean promoting) { this.id = id; this.promoting = promoting; }
	}
	private final File root;
	final File staging;
	private final Operations operations;
	private final List<Entry> entries = new ArrayList<>();
	private boolean committed;
	private boolean settled;
	private RandomAccessFile ownership;

	static ChooserTransaction begin(File cache) throws IOException {
		ensureRecovered(cache);
		return new ChooserTransaction(cache, FILES);
	}

	static void ensureRecovered(File cache) throws IOException {
		recover(cache, FILES);
	}

	ChooserTransaction(File cache, Operations operations) throws IOException {
		this.root = ChooserFiles.directory(cache);
		this.operations = operations;
		File parent = directory(new File(root, ".pending"));
		synchronized (ChooserTransaction.class) {
			try (RandomAccessFile lock = lockFile(parent); FileLock ignored = lock.getChannel().lock()) {
				File created = null;
				for (int attempt = 0; attempt < 10; attempt++) {
					File candidate = new File(parent, UUID.randomUUID().toString());
					if (candidate.mkdir()) { created = candidate; break; }
				}
				if (created == null) throw failure();
				staging = created;
				ownership = lockFile(staging);
				try { ownership.getChannel().lock(); }
				catch (IOException | RuntimeException error) { ownership.close(); throw error; }
				live.add(staging.getPath());
			}
		}
	}

	File create() throws IOException {
		if (committed || settled) throw failure();
		for (int attempt = 0; attempt < 10; attempt++) {
			String id = UUID.randomUUID().toString();
			File file = new File(staging, id);
			if (!new File(root, id).exists() && file.createNewFile()) {
				entries.add(new Entry(id, false));
				return file;
			}
		}
		throw failure();
	}

	File destination(File staged) throws IOException {
		if (!staged.getParentFile().equals(staging) || !ChooserFiles.isId(staged.getName())) throw failure();
		return new File(root, staged.getName());
	}

	void commit() throws IOException { commit(() -> false); }

	void commit(BooleanSupplier canceled) throws IOException {
		if (committed || settled) throw failure();
		String[] names = root.list();
		if (names == null) throw failure();
		Set<String> existing = new HashSet<>(Arrays.asList(names));
		for (Entry entry : entries) {
			checkCanceled(canceled);
			regular(new File(staging, entry.id));
			File target = new File(root, entry.id);
			if (existing.contains(entry.id) || !target.getCanonicalFile().equals(target.getAbsoluteFile())) throw failure();
			entry.promoting = true;
		}
		// One atomic intent record covers the batch; source absence proves promotion.
		saveIntent();
		for (Entry entry : entries) {
			checkCanceled(canceled);
			if (!operations.move(new File(staging, entry.id), new File(root, entry.id))) throw failure();
		}
		checkCanceled(canceled);
		committed = true;
	}

	void finish(boolean delivered) {
		try { finishChecked(delivered); }
		catch (IOException error) { diagnostic(); }
	}

	synchronized void finishChecked(boolean delivered) throws IOException {
		if (settled) return;
		File parent = staging.getParentFile();
		synchronized (ChooserTransaction.class) {
			try (RandomAccessFile lock = lockFile(parent); FileLock ignored = lock.getChannel().lock()) {
				if (ChooserFiles.entryExists(staging)) {
					if (!delivered || !committed) {
						// The promotion intent was saved before any move. Rollback must
						// also work when the failed copy has used all available space.
						rollback(root, staging, entries, operations);
						removeStaging(staging, operations);
					} else {
						claim();
						try { removeStaging(staging, operations); }
						catch (IOException error) { diagnostic(); }
					}
				}
				else if (delivered && committed) throw failure();
				settled = true;
			}
			finally {
				close();
			}
		}
	}

	@Override public void close() throws IOException {
		synchronized (ChooserTransaction.class) {
			live.remove(staging.getPath());
			if (ownership != null) { ownership.close(); ownership = null; }
		}
	}

	static void release(File cache, String id) throws IOException {
		if (!ChooserFiles.isId(id)) throw new ChooserError(ChooserError.Code.INVALID_ARGUMENT, "Expected a managed file id.");
		recover(cache, FILES, id);
		ChooserFiles.release(cache, id);
	}

	List<String> ids() {
		List<String> ids = new ArrayList<>();
		for (Entry entry : entries) ids.add(entry.id);
		return ids;
	}

	private void saveIntent() throws IOException {
		StringBuilder journal = new StringBuilder("chooser-1\npending\n");
		for (Entry entry : entries) journal.append(entry.promoting ? "p:" : "s:").append(entry.id).append('\n');
		File temp = new File(staging, "journal.tmp");
		if (ChooserFiles.entryExists(temp)) regular(temp);
		try (FileOutputStream output = new FileOutputStream(temp)) {
			output.write(journal.toString().getBytes(StandardCharsets.US_ASCII));
			output.getFD().sync();
		}
		File journalFile = new File(staging, "journal");
		if (ChooserFiles.entryExists(journalFile)) regular(journalFile);
		if (!operations.move(temp, journalFile)) throw failure();
	}

	private void claim() throws IOException {
		File claimed = new File(staging, "journal.claimed");
		if (ChooserFiles.entryExists(claimed) ||
			!operations.move(regular(new File(staging, "journal")), claimed)) throw failure();
	}

	/** Only abandoned transactions are eligible for recovery. */
	static void recover(File cache, Operations operations) throws IOException {
		recover(cache, operations, null);
	}

	private static synchronized void recover(File cache, Operations operations, String id) throws IOException {
		File root = ChooserFiles.directory(cache);
		File parent = directory(new File(root, ".pending"));
		try (RandomAccessFile lock = lockFile(parent); FileLock ignored = lock.getChannel().lock()) {
			recoverFolders(root, parent, operations, id);
		}
	}

	private static void recoverFolders(File root, File parent, Operations operations, String id) throws IOException {
		File[] children = parent.listFiles();
		if (children == null) throw failure();
		for (File folder : children) {
			if (folder.getName().equals(".lock") || live.contains(folder.getPath())) continue;
			boolean matching = false;
			try {
				if (!ChooserFiles.isId(folder.getName())) throw failure();
				if (!folder.isDirectory() || !folder.getCanonicalFile().equals(folder.getAbsoluteFile())) throw failure();
				matching = id != null && ChooserFiles.entryExists(new File(folder, id));
				try (RandomAccessFile owner = lockFile(folder); FileLock held = owner.getChannel().tryLock()) {
					if (held == null) {
						if (matching) throw failure();
						continue;
					}
					List<Entry> entries = new ArrayList<>();
					boolean complete = readJournal(folder, entries);
					matching = matching || (id != null && entries.stream().anyMatch(entry -> entry.id.equals(id)));
					if (id != null && !matching) continue;
					if (!complete) rollback(root, folder, entries, operations);
					removeStaging(folder, operations);
				}
			}
			catch (IOException error) {
				if (matching) throw error;
				diagnostic();
			}
		}
	}

	private static boolean readJournal(File folder, List<Entry> entries) throws IOException {
		File journal = new File(folder, "journal");
		File claimed = new File(folder, "journal.claimed");
		if (ChooserFiles.entryExists(claimed)) {
			regular(claimed);
			if (ChooserFiles.entryExists(journal)) throw failure();
			return true;
		}
		if (!ChooserFiles.entryExists(journal)) return false;
		regular(journal);
		try (BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(journal), StandardCharsets.US_ASCII))) {
			if (!"chooser-1".equals(record(reader))) throw failure();
			String phase = record(reader);
			if (!"pending".equals(phase) && !"committed".equals(phase)) throw failure();
			Set<String> ids = new HashSet<>();
			String line;
			while ((line = record(reader)) != null) {
				if (!(line.startsWith("s:") || line.startsWith("p:"))) throw failure();
				String id = line.substring(2);
				if (!ChooserFiles.isId(id) || !ids.add(id)) throw failure();
				entries.add(new Entry(id, line.startsWith("p:")));
			}
			return "committed".equals(phase);
		}
	}

	private static RandomAccessFile lockFile(File folder) throws IOException {
		File file = new File(folder, ".lock");
		if (ChooserFiles.entryExists(file)) regular(file);
		return new RandomAccessFile(file, "rw");
	}

	private static String record(BufferedReader reader) throws IOException {
		StringBuilder line = new StringBuilder();
		int value;
		while ((value = reader.read()) != -1 && value != '\n') {
			if (value > 127 || line.length() >= 40) throw failure();
			line.append((char) value);
		}
		return value == -1 && line.length() == 0 ? null : line.toString();
	}

	private static void rollback(File root, File folder, List<Entry> entries, Operations operations) throws IOException {
		// Do not remove staged sources until all promoted-file deletions succeed.
		boolean failed = false;
		for (Entry entry : entries) {
			try {
				File source = new File(folder, entry.id);
				if (entry.promoting && !source.exists()) removeRegular(new File(root, entry.id), operations);
			}
			catch (IOException error) { failed = true; }
		}
		if (failed) throw failure();
	}

	private static void removeStaging(File folder, Operations operations) throws IOException {
		File[] files = folder.listFiles();
		if (files == null) throw failure();
		// Validate the complete flat directory before deleting any journal evidence.
		for (File file : files) {
			String name = file.getName();
			if (!ChooserFiles.isId(name) && !name.equals("journal") && !name.equals("journal.tmp") &&
				!name.equals("journal.claimed") && !name.equals(".lock")) throw failure();
			regular(file);
		}
		for (File file : files) if (ChooserFiles.isId(file.getName())) removeRegular(file, operations);
		removeRegular(new File(folder, "journal.tmp"), operations);
		removeRegular(new File(folder, "journal"), operations);
		removeRegular(new File(folder, "journal.claimed"), operations);
		removeRegular(new File(folder, ".lock"), operations);
		if (!operations.delete(folder)) throw failure();
	}
	private static void removeRegular(File file, Operations operations) throws IOException {
		if (!file.getCanonicalFile().equals(file.getAbsoluteFile())) throw failure();
		if (file.exists() && !operations.delete(regular(file))) throw failure();
	}
	private static File regular(File file) throws IOException {
		if (!file.getCanonicalFile().equals(file.getAbsoluteFile()) || !file.isFile()) throw failure();
		return file;
	}
	private static File directory(File file) throws IOException {
		if (!file.getCanonicalFile().equals(file.getAbsoluteFile())) throw failure();
		if (!file.isDirectory() && !file.mkdir() && !file.isDirectory()) throw failure();
		return file;
	}
	private static void checkCanceled(BooleanSupplier canceled) throws ChooserError {
		if (canceled.getAsBoolean()) throw new ChooserError(ChooserError.Code.READ_INTERRUPTED, "Request was reset.");
	}
	private static ChooserError failure() { return new ChooserError(ChooserError.Code.CACHE_FAILED, "Cache transaction could not be completed."); }
	private static void diagnostic() { LOG.warning("Chooser cache cleanup/recovery incomplete; private entries retained for retry."); }
}
