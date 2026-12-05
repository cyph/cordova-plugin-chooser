import Foundation
import Darwin

final class ChooserTransaction {
	static let housekeeping = DispatchQueue(label: "com.cyph.cordova.chooser.cache", qos: .utility)
	private static let initialization = NSLock()
	// Every access is protected by initialization; NSLock supplies the isolation
	// which Swift's actor checker cannot infer for this legacy synchronous API.
	#if compiler(>=5.10)
	nonisolated(unsafe) private static var live = Set<String>()
	#else
	private static var live = Set<String>()
	#endif
	struct Operations {
		var move: (URL, URL) throws -> Void
		var remove: (URL) throws -> Void
		static var files: Operations { return Operations(move: { from, to in
			try FileManager.default.moveItem(at: from, to: to)
		}, remove: { try FileManager.default.removeItem(at: $0) }) }
	}
	private struct Entry {
		let id: String
		var promoting: Bool
	}
	private let root: URL
	let staging: URL
	private let operations: Operations
	private var entries: [Entry] = []
	private var committed = false
	private var settled = false
	private let cleanup = NSLock()

	static func begin(in cache: URL) throws -> ChooserTransaction {
		try recover(in: cache)
		return try ChooserTransaction(cache: cache)
	}

	init(cache: URL, operations: Operations = .files) throws {
		self.root = try ChooserFiles.directory(in: cache)
		self.operations = operations
		Self.initialization.lock(); defer { Self.initialization.unlock() }
		let parent = try Self.directory(root.appendingPathComponent(".pending", isDirectory: true))
		var allocated: URL?
		for _ in 0..<10 {
			let candidate = parent.appendingPathComponent(UUID().uuidString.lowercased(), isDirectory: true)
			if candidate.path.withCString({ Darwin.mkdir($0, mode_t(0o700)) }) == 0 {
				allocated = candidate
				break
			}
			if errno != EEXIST { throw Self.failure() }
		}
		guard let folder = allocated else { throw Self.failure() }
		staging = folder
		Self.live.insert(folder.path)
	}

	deinit { abandon() }

	// Called after ownership ends and by the crash-recovery fixtures.
	func abandon() {
		Self.initialization.lock(); defer { Self.initialization.unlock() }
		Self.live.remove(staging.path)
	}

	func create() throws -> URL {
		cleanup.lock(); defer { cleanup.unlock() }
		guard !committed, !settled else { throw Self.failure() }
		let file = try ChooserFiles.createFile(in: staging)
		guard !FileManager.default.fileExists(atPath: root.appendingPathComponent(file.lastPathComponent).path) else {
			try operations.remove(file)
			throw Self.failure()
		}
		entries.append(Entry(id: file.lastPathComponent, promoting: false))
		return file
	}

	func destination(for file: URL) throws -> URL {
		guard file.deletingLastPathComponent().standardizedFileURL.path == staging.standardizedFileURL.path,
			ChooserFiles.isID(file.lastPathComponent) else { throw Self.failure() }
		return root.appendingPathComponent(file.lastPathComponent)
	}

	func commit(canceled: () -> Bool = { false }) throws {
		cleanup.lock(); defer { cleanup.unlock() }
		guard !committed, !settled else { throw Self.failure() }
		let existing = Set(try FileManager.default.contentsOfDirectory(atPath: root.path))
		for index in entries.indices {
			try Self.checkCanceled(canceled)
			let source = staging.appendingPathComponent(entries[index].id)
			let target = root.appendingPathComponent(entries[index].id)
			try Self.regular(source)
			try Self.canonical(target)
			guard !existing.contains(entries[index].id) else { throw Self.failure() }
			entries[index].promoting = true
		}
		try saveIntent()
		for entry in entries {
			try Self.checkCanceled(canceled)
			try operations.move(staging.appendingPathComponent(entry.id), root.appendingPathComponent(entry.id))
		}
		try Self.checkCanceled(canceled)
		committed = true
	}

	var fileIDs: [String] {
		cleanup.lock(); defer { cleanup.unlock() }
		return entries.map { $0.id }
	}

	func prepareTemporary() throws {
		cleanup.lock(); defer { cleanup.unlock() }
		guard !settled else { throw Self.failure() }
		try saveIntent()
	}

	func releaseTemporary(_ id: String) throws {
		cleanup.lock(); defer { cleanup.unlock() }
		guard !settled, entries.contains(where: { $0.id == id }) else { return }
		try Self.removeRegular(staging.appendingPathComponent(id), operations: operations)
		let remaining = entries.filter { $0.id != id }
		if remaining.isEmpty {
			try Self.removeStaging(staging, operations: operations)
			settled = true
			abandon()
		}
		entries = remaining
	}

	static func release(in cache: URL, id: String) throws {
		guard ChooserFiles.isID(id) else {
			throw ChooserFailure(code: .invalidArgument, detail: "Expected a managed file id.")
		}
		try recover(in: cache, id: id)
		try ChooserFiles.release(in: cache, id: id)
	}

	func finish(delivered: Bool) {
		do { try finishChecked(delivered: delivered) }
		catch { Self.diagnostic() }
	}

	func finishChecked(delivered: Bool) throws {
		cleanup.lock(); defer { cleanup.unlock() }
		guard !settled else { return }
		defer { abandon() }
		if try ChooserFiles.entryExists(staging) {
			if !delivered || !committed {
				// The promotion intent already exists if any file was moved.
				// A failed copy must be removable even on a full filesystem.
				try Self.rollback(root: root, folder: staging, entries: entries, operations: operations)
				try Self.removeStaging(staging, operations: operations)
			} else {
				let journal = staging.appendingPathComponent("journal")
				let claimed = staging.appendingPathComponent("journal.claimed")
				try Self.regular(journal)
				guard try !ChooserFiles.entryExists(claimed) else { throw Self.failure() }
				try Self.rename(journal, to: claimed)
				do { try Self.removeStaging(staging, operations: operations) }
				catch { Self.diagnostic() }
			}
		} else if delivered && committed {
			throw Self.failure()
		}
		settled = true
	}

	private func saveIntent() throws {
		let journal = "chooser-1\npending\n" +
			entries.map { ($0.promoting ? "p:" : "s:") + $0.id + "\n" }.joined()
		let file = staging.appendingPathComponent("journal")
		let temp = staging.appendingPathComponent("journal.tmp")
		try Self.canonical(file)
		try Self.canonical(temp)
		if try ChooserFiles.entryExists(file) { try Self.regular(file) }
		if try ChooserFiles.entryExists(temp) { try Self.regular(temp) }
		try Data(journal.utf8).write(to: temp)
		// A fixed temporary name is recoverable even if the process dies during a write.
		try Self.rename(temp, to: file)
	}

	private static func rename(_ source: URL, to destination: URL) throws {
		let result = source.path.withCString { from in destination.path.withCString { to in Darwin.rename(from, to) } }
		guard result == 0 else { throw failure() }
	}

	/** Only clean abandoned work. The iOS app cache is private to the process's app. */
	static func recover(in cache: URL, operations: Operations = .files, id: String? = nil) throws {
		initialization.lock(); defer { initialization.unlock() }
		let root = try ChooserFiles.directory(in: cache)
		let parent = try directory(root.appendingPathComponent(".pending", isDirectory: true))
		for folder in try FileManager.default.contentsOfDirectory(at: parent, includingPropertiesForKeys: nil) {
			let name = folder.lastPathComponent
			// Foundation can return a different URL spelling during enumeration.
			// Build the ownership key with the same parent and directory hint as mkdir.
			if live.contains(parent.appendingPathComponent(name, isDirectory: true).path) { continue }
			var matching = false
			do {
				guard ChooserFiles.isID(name) else { throw failure() }
				_ = try directory(folder)
				if let id = id { matching = try ChooserFiles.entryExists(folder.appendingPathComponent(id)) }
				let journal = folder.appendingPathComponent("journal")
				let claimed = folder.appendingPathComponent("journal.claimed")
				var entries: [Entry] = []
				var committed = try ChooserFiles.entryExists(claimed)
				let hasJournal = try ChooserFiles.entryExists(journal)
				if committed {
					try regular(claimed)
					guard !hasJournal else { throw failure() }
				}
				if hasJournal {
					try regular(journal)
					let lines = try records(journal)
					guard lines.count >= 2, lines[0] == "chooser-1", ["pending", "committed"].contains(lines[1]) else { throw failure() }
					committed = lines[1] == "committed"
					var ids = Set<String>()
					for line in lines.dropFirst(2) {
						guard line.hasPrefix("s:") || line.hasPrefix("p:") else { throw failure() }
						let id = String(line.dropFirst(2))
						guard ChooserFiles.isID(id), ids.insert(id).inserted else { throw failure() }
						entries.append(Entry(id: id, promoting: line.hasPrefix("p:")))
					}
				}
				if let id = id {
					matching = matching || entries.contains(where: { $0.id == id })
					if !matching { continue }
				}
				if !committed { try rollback(root: root, folder: folder, entries: entries, operations: operations) }
				try removeStaging(folder, operations: operations)
			}
			catch {
				if matching { throw error }
				diagnostic()
			}
		}
	}

	private static func records(_ file: URL) throws -> [String] {
		guard let input = InputStream(url: file) else { throw failure() }
		input.open(); defer { input.close() }
		var buffer = [UInt8](repeating: 0, count: 4096)
		var line: [UInt8] = []
		var lines: [String] = []
		while true {
			let count = input.read(&buffer, maxLength: buffer.count)
			if count < 0 { throw failure() }
			if count == 0 { break }
			for byte in buffer.prefix(count) {
				if byte == 10 { lines.append(String(decoding: line, as: UTF8.self)); line.removeAll(keepingCapacity: true) }
				else {
					guard byte < 128, line.count < 40 else { throw failure() }
					line.append(byte)
				}
			}
		}
		if !line.isEmpty { lines.append(String(decoding: line, as: UTF8.self)) }
		return lines
	}

	private static func rollback(root: URL, folder: URL, entries: [Entry], operations: Operations) throws {
		var failed = false
		for entry in entries where entry.promoting {
			do {
				let source = folder.appendingPathComponent(entry.id)
				if !FileManager.default.fileExists(atPath: source.path) {
					try removeRegular(root.appendingPathComponent(entry.id), operations: operations)
				}
			}
			catch { failed = true }
		}
		if failed { throw failure() }
	}

	private static func removeStaging(_ folder: URL, operations: Operations) throws {
		let files = try FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: nil)
		for file in files {
			guard ChooserFiles.isID(file.lastPathComponent) ||
				["journal", "journal.tmp", "journal.claimed"].contains(file.lastPathComponent) else { throw failure() }
			try regular(file)
		}
		for file in files where !file.lastPathComponent.hasPrefix("journal") { try removeRegular(file, operations: operations) }
		try removeRegular(folder.appendingPathComponent("journal.tmp"), operations: operations)
		try removeRegular(folder.appendingPathComponent("journal"), operations: operations)
		try removeRegular(folder.appendingPathComponent("journal.claimed"), operations: operations)
		try operations.remove(folder)
	}
	private static func removeRegular(_ file: URL, operations: Operations) throws {
		try canonical(file)
		if FileManager.default.fileExists(atPath: file.path) { try regular(file); try operations.remove(file) }
	}
	private static func canonical(_ file: URL) throws {
		guard file.resolvingSymlinksInPath().standardizedFileURL.path == file.standardizedFileURL.path else { throw failure() }
	}
	private static func regular(_ file: URL) throws {
		try canonical(file)
		guard try file.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile == true else { throw failure() }
	}
	private static func directory(_ file: URL) throws -> URL {
		try canonical(file)
		try FileManager.default.createDirectory(at: file, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
		return file
	}
	private static func checkCanceled(_ canceled: () -> Bool) throws {
		if canceled() { throw ChooserFailure(code: .readInterrupted, detail: "Request was reset.") }
	}
	private static func failure() -> ChooserFailure { return ChooserFailure(code: .cacheFailed, detail: "Cache transaction could not be completed.") }
	private static func diagnostic() { NSLog("Chooser cache cleanup/recovery incomplete; private entries retained for retry.") }
}
