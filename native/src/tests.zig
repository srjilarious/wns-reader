// Copyright (c) 2026 Jeff DeWall
// SPDX-License-Identifier: GPL-3.0-or-later

//! Host tests for wns-reader's own Zig: the JNI layer's modules, run
//! against the fixtures in testdata/. gw-yomi tests itself.

const std = @import("std");
const diag = @import("diag.zig");
const library = @import("library.zig");
const Book = @import("book.zig").Book;
const dictionaries = @import("dictionaries.zig");
const bookmarks = @import("bookmarks.zig");
const ebook = @import("ebook.zig");

const probe_cbz = @embedFile("probe_cbz");
const mini_dict_zip = @embedFile("mini_dict_zip");
const mini_freq_zip = @embedFile("mini_freq_zip");
const mini_de_zip = @embedFile("mini_de_zip");
const mini_epub = @embedFile("mini_epub");

test {
    _ = diag;
}

/// A scratch directory and its absolute path.
const Scratch = struct {
    tmp: std.testing.TmpDir,
    path_buf: [std.fs.max_path_bytes]u8 = undefined,
    path: []const u8 = "",

    fn init(self: *Scratch) !void {
        self.tmp = std.testing.tmpDir(.{ .iterate = true });
        self.path = self.path_buf[0..try self.tmp.dir.realPath(std.testing.io, &self.path_buf)];
    }

    fn join(self: *const Scratch, alloc: std.mem.Allocator, name: []const u8) ![]u8 {
        return std.fs.path.join(alloc, &.{ self.path, name });
    }
};


test "library lists folders first, then books and archives, in natural order" {
    const io = std.testing.io;
    var arena_state: std.heap.ArenaAllocator = .init(std.testing.allocator);
    defer arena_state.deinit();
    const arena = arena_state.allocator();

    var scratch: Scratch = .{ .tmp = undefined };
    try scratch.init();
    defer scratch.tmp.cleanup();
    const d = scratch.tmp.dir;
    try d.createDirPath(io, "Series");
    try d.createDirPath(io, "Vol10");
    try d.createDirPath(io, "Vol2");
    try d.writeFile(io, .{ .sub_path = "Vol2/001.png", .data = "x" });
    try d.writeFile(io, .{ .sub_path = "Vol10/001.png", .data = "x" });
    try d.writeFile(io, .{ .sub_path = "Vol2.mokuro", .data = "{}" });
    try d.writeFile(io, .{ .sub_path = "Extra.cbz", .data = probe_cbz });
    try d.writeFile(io, .{ .sub_path = "notes.txt", .data = "" });
    try d.writeFile(io, .{ .sub_path = ".hidden.cbz", .data = "" });

    const entries = try library.list(arena, io, scratch.path);
    try std.testing.expectEqual(4, entries.len);
    try std.testing.expectEqualStrings("Series", entries[0].name);
    try std.testing.expectEqual(library.Kind.folder, entries[0].kind);
    try std.testing.expectEqualStrings("Extra.cbz", entries[1].name);
    try std.testing.expectEqual(library.Kind.archive, entries[1].kind);
    try std.testing.expectEqualStrings("Vol2", entries[2].name);
    try std.testing.expectEqual(library.Kind.book, entries[2].kind);
    try std.testing.expect(entries[2].ocr);
    try std.testing.expectEqualStrings("Vol10", entries[3].name);
    try std.testing.expect(!entries[3].ocr);
}

test "a book reports its pages, its OCR text and the bubble under a point" {
    const alloc = std.testing.allocator;
    const io = std.testing.io;

    var scratch: Scratch = .{ .tmp = undefined };
    try scratch.init();
    defer scratch.tmp.cleanup();
    try scratch.tmp.dir.writeFile(io, .{ .sub_path = "probe.cbz", .data = probe_cbz });
    const path = try scratch.join(alloc, "probe.cbz");
    defer alloc.free(path);

    const book = try Book.open(alloc, io, path);
    defer book.close();

    var info: std.Io.Writer.Allocating = .init(alloc);
    defer info.deinit();
    try book.writeInfo(7, &info.writer);
    try std.testing.expectEqualStrings(
        \\{"book":7,"title":"probe","pages":["001.png","002.png"],"ocr":true,"ocr_pages":1}
    , info.written());

    var text: std.Io.Writer.Allocating = .init(alloc);
    defer text.deinit();
    try book.writePageText(alloc, 0, &text.writer);
    const PageText = struct {
        width: u32,
        height: u32,
        blocks: []const struct { box: [4]i64, vertical: bool, text: []const u8 },
        order: []const usize,
    };
    const parsed = try std.json.parseFromSlice(PageText, alloc, text.written(), .{});
    defer parsed.deinit();
    try std.testing.expectEqual(2, parsed.value.blocks.len);
    // The bubble's lines joined back into running text.
    try std.testing.expectEqualStrings("食べなかったです", parsed.value.blocks[0].text);
    // Right to left: the right-hand bubble first.
    try std.testing.expectEqualSlices(usize, &.{ 1, 0 }, parsed.value.order);

    try std.testing.expectEqual(@as(?usize, 1), book.blockAt(0, 2, 0));
    try std.testing.expectEqual(@as(?usize, null), book.blockAt(1, 0, 0));

    const png = try book.readPage(alloc, 1);
    defer alloc.free(png);
    try std.testing.expect(std.mem.startsWith(u8, png, "\x89PNG"));
}

const LookupResult = struct {
    found: bool,
    start: usize = 0,
    groups: []const struct {
        term: []const u8,
        reading: []const u8,
        length: usize,
        reason: ?[]const u8,
        frequency: ?[]const u8,
        tags: []const struct { label: []const u8, category: []const u8 },
        senses: []const struct { text: []const u8, tags: []const struct { label: []const u8, category: []const u8 } },
        spellings: []const struct { term: []const u8, reading: []const u8 },
        headline: []const u8 = "",
    } = &.{},
};

fn installZip(alloc: std.mem.Allocator, io: std.Io, scratch: *const Scratch, name: []const u8, bytes: []const u8, root: []const u8) !dictionaries.Slot {
    try scratch.tmp.dir.writeFile(io, .{ .sub_path = name, .data = bytes });
    const zip = try scratch.join(alloc, name);
    defer alloc.free(zip);
    const inst = try dictionaries.Install.begin(alloc, io, zip, root, .ja);
    defer inst.deinit();
    var steps: usize = 0;
    while (inst.phase != .done) : (steps += 1) {
        try inst.step();
        try std.testing.expect(steps < 100);
    }
    return inst.slot;
}

test "installing Yomitan zips, then a deinflecting lookup ranked by frequency" {
    const alloc = std.testing.allocator;
    const io = std.testing.io;

    var scratch: Scratch = .{ .tmp = undefined };
    try scratch.init();
    defer scratch.tmp.cleanup();
    const root = try scratch.join(alloc, "dictionaries");
    defer alloc.free(root);

    try std.testing.expectEqual(dictionaries.Slot.terms, try installZip(alloc, io, &scratch, "mini-dict.zip", mini_dict_zip, root));
    try std.testing.expectEqual(dictionaries.Slot.frequency, try installZip(alloc, io, &scratch, "mini-freq.zip", mini_freq_zip, root));

    // Only the index is kept; the staging JSON is gone.
    var root_dir = try std.Io.Dir.cwd().openDir(io, root, .{ .iterate = true });
    defer root_dir.close(io);
    try root_dir.access(io, "terms/index.sqlite3", .{});
    try std.testing.expectError(error.FileNotFound, root_dir.access(io, ".staging", .{}));

    var lib: dictionaries.Library = .{ .alloc = alloc, .io = io };
    lib.reopen(root, .ja, .rank);
    defer lib.closeSlot(.ja, .terms);
    defer lib.closeSlot(.ja, .frequency);

    var status: std.Io.Writer.Allocating = .init(alloc);
    defer status.deinit();
    try lib.writeStatus(.ja, &status.writer);
    try std.testing.expectEqualStrings(
        \\{"language":"ja","terms":{"installed":true,"title":"Mini Dictionary"},"frequency":{"installed":true,"title":"Mini Frequency"},"order":"rank"}
    , status.written());

    // "食べなかったです", looked up from its first character: the whole
    // thing is 食べる's polite negative past.
    var out: std.Io.Writer.Allocating = .init(alloc);
    defer out.deinit();
    try lib.writeLookup(alloc, .ja, "食べなかったです", 0, &out.writer);
    const parsed = try std.json.parseFromSlice(LookupResult, alloc, out.written(), .{});
    defer parsed.deinit();
    const result = parsed.value;
    try std.testing.expect(result.found);
    const top = result.groups[0];
    try std.testing.expectEqualStrings("食べる", top.term);
    try std.testing.expectEqualStrings("たべる", top.reading);
    try std.testing.expectEqual(8, top.length);
    try std.testing.expect(std.mem.indexOf(u8, top.reason.?, "negative") != null);
    try std.testing.expectEqualStrings("500", top.frequency.?);
    try std.testing.expectEqualStrings("to eat", top.senses[0].text);

    // Offsets are codepoints: 今日 starts at the 9th character of this text.
    out.clearRetainingCapacity();
    try lib.writeLookup(alloc, .ja, "食べなかった今日は", 6, &out.writer);
    const second = try std.json.parseFromSlice(LookupResult, alloc, out.written(), .{});
    defer second.deinit();
    try std.testing.expectEqual(6, second.value.start);
    try std.testing.expectEqualStrings("今日", second.value.groups[0].term);
    try std.testing.expectEqual(2, second.value.groups[0].length);
}

test "lookup with no dictionary says so instead of failing" {
    var lib: dictionaries.Library = .{ .alloc = std.testing.allocator, .io = std.testing.io };
    var out: std.Io.Writer.Allocating = .init(std.testing.allocator);
    defer out.deinit();
    try lib.writeLookup(std.testing.allocator, .ja, "食べる", 0, &out.writer);
    try std.testing.expectEqualStrings(
        \\{"found":false,"no_dictionary":true}
    , out.written());
}

test "a zip that isn't a Yomitan dictionary is refused" {
    const alloc = std.testing.allocator;
    const io = std.testing.io;
    var scratch: Scratch = .{ .tmp = undefined };
    try scratch.init();
    defer scratch.tmp.cleanup();
    try scratch.tmp.dir.writeFile(io, .{ .sub_path = "book.cbz", .data = probe_cbz });
    const zip = try scratch.join(alloc, "book.cbz");
    defer alloc.free(zip);
    try std.testing.expectError(error.NotAYomitanDictionary, dictionaries.Install.begin(alloc, io, zip, scratch.path, .ja));
}

test "codepoint offsets convert to byte offsets" {
    try std.testing.expectEqual(0, dictionaries.codepointToByte("𠮷野家", 0));
    try std.testing.expectEqual(4, dictionaries.codepointToByte("𠮷野家", 1));
    try std.testing.expectEqual(10, dictionaries.codepointToByte("𠮷野家", 9));
    try std.testing.expectEqual(3, dictionaries.codepointCount("𠮷野家"));
}

// A real dictionary, when WNS_TEST_DICTIONARY names its zip: installs it
// and looks up a conjugated verb. Skipped otherwise -- Jitendex is ~40 MB
// and takes a while to index.
//
//   WNS_TEST_DICTIONARY=~/Downloads/jitendex-yomitan.zip zig build test -Doptimize=ReleaseSafe
test "a real Yomitan dictionary installs and deinflects (opt-in)" {
    const alloc = std.testing.allocator;
    const io = std.testing.io;
    const zip = std.testing.environ.getAlloc(alloc, "WNS_TEST_DICTIONARY") catch return error.SkipZigTest;
    defer alloc.free(zip);

    var scratch: Scratch = .{ .tmp = undefined };
    try scratch.init();
    defer scratch.tmp.cleanup();
    const root = try scratch.join(alloc, "dictionaries");
    defer alloc.free(root);

    const started = std.Io.Clock.awake.now(io);
    const inst = try dictionaries.Install.begin(alloc, io, zip, root, .ja);
    var steps: usize = 0;
    while (inst.phase != .done) : (steps += 1) try inst.step();
    const slot = inst.slot;
    inst.deinit();
    const took = started.durationTo(std.Io.Clock.awake.now(io));
    std.debug.print("\ninstalled {s} as {s} in {d} steps, {d} ms\n", .{ zip, @tagName(slot), steps, took.toMilliseconds() });

    var lib: dictionaries.Library = .{ .alloc = alloc, .io = io };
    lib.reopen(root, .ja, .rank);
    defer lib.closeSlot(.ja, .terms);
    var out: std.Io.Writer.Allocating = .init(alloc);
    defer out.deinit();
    try lib.writeLookup(alloc, .ja, "食べなかったです", 0, &out.writer);
    const parsed = try std.json.parseFromSlice(LookupResult, alloc, out.written(), .{ .ignore_unknown_fields = true, .allocate = .alloc_always });
    defer parsed.deinit();
    std.debug.print("top hit: {s} ({s}) -- {s}\n", .{ parsed.value.groups[0].term, parsed.value.groups[0].reason orelse "-", parsed.value.groups[0].senses[0].text });
    try std.testing.expectEqualStrings("食べる", parsed.value.groups[0].term);
}

const assistant = @import("assistant.zig");
const cards = @import("cards.zig");

test "an AI question goes out as an Anthropic request, and its answer comes back from the cache" {
    const alloc = std.testing.allocator;
    const io = std.testing.io;
    var scratch: Scratch = .{ .tmp = undefined };
    try scratch.init();
    defer scratch.tmp.cleanup();
    const cache_path = try scratch.join(alloc, "ai-cache.sqlite3");
    defer alloc.free(cache_path);

    var helper: assistant.Assistant = .{ .alloc = alloc, .io = io };
    try helper.openCache(cache_path);
    defer helper.closeCache();

    const question: assistant.Question = .{
        .provider = "anthropic",
        .api_key = "sk-test",
        .dialog = "今日は何も食べなかった",
        .next = "お腹がすいた",
        .highlight = "食べなかった",
    };
    var out: std.Io.Writer.Allocating = .init(alloc);
    defer out.deinit();
    try helper.writePrepare(alloc, question, &out.writer);

    const Request = struct {
        cached: bool,
        key: []const u8,
        url: []const u8 = "",
        headers: []const struct { name: []const u8, value: []const u8, secret: bool } = &.{},
        body: []const u8 = "",
        answer: []const u8 = "",
    };
    const req = try std.json.parseFromSlice(Request, alloc, out.written(), .{ .ignore_unknown_fields = true, .allocate = .alloc_always });
    defer req.deinit();
    try std.testing.expect(!req.value.cached);
    try std.testing.expectEqualStrings("https://api.anthropic.com/v1/messages", req.value.url);
    try std.testing.expectEqualStrings("x-api-key", req.value.headers[req.value.headers.len - 1].name);
    try std.testing.expect(std.mem.indexOf(u8, req.value.body, "\"model\":\"claude-opus-5-5\"") != null);
    try std.testing.expect(std.mem.indexOf(u8, req.value.body, "Highlighted: 食べなかった") != null);

    // The reply, as the Messages API sends it, with a thinking block first.
    const reply_body =
        \\{"type":"message","role":"assistant","stop_reason":"end_turn","content":[
        \\{"type":"thinking","thinking":""},
        \\{"type":"text","text":"**I didn't eat anything today.**"}]}
    ;
    out.clearRetainingCapacity();
    try helper.writeFinish(alloc, .{ .provider = "anthropic", .status = 200, .body = reply_body, .key = req.value.key }, &out.writer);
    try std.testing.expectEqualStrings(
        \\{"answer":"I didn't eat anything today."}
    , out.written());

    out.clearRetainingCapacity();
    try helper.writePrepare(alloc, question, &out.writer);
    const again = try std.json.parseFromSlice(Request, alloc, out.written(), .{ .ignore_unknown_fields = true, .allocate = .alloc_always });
    defer again.deinit();
    try std.testing.expect(again.value.cached);
    try std.testing.expectEqualStrings("I didn't eat anything today.", again.value.answer);
}

const study = @import("study.zig");
const learn = @import("gw_yomi").learn;

/// An Anthropic Messages reply carrying `text`.
fn anthropicBody(alloc: std.mem.Allocator, text: []const u8) ![]u8 {
    var out: std.Io.Writer.Allocating = .init(alloc);
    defer out.deinit();
    try std.json.Stringify.value(.{ .type = "message", .role = "assistant", .content = .{.{ .type = "text", .text = text }} }, .{}, &out.writer);
    return out.toOwnedSlice();
}

test "a follow-up question is answered, its points logged, and the conversation comes back with the translation" {
    const alloc = std.testing.allocator;
    const io = std.testing.io;
    var scratch: Scratch = .{ .tmp = undefined };
    try scratch.init();
    defer scratch.tmp.cleanup();
    const cache_path = try scratch.join(alloc, "ai-cache.sqlite3");
    defer alloc.free(cache_path);
    const learn_dir = try scratch.join(alloc, "learn");
    defer alloc.free(learn_dir);

    var learner: study.Study = .{ .alloc = alloc, .io = io };
    defer learner.close();
    var out: std.Io.Writer.Allocating = .init(alloc);
    defer out.deinit();
    try learner.writeOpen(.{ .dir = learn_dir, .device = "tablet", .level = "n4" }, &out.writer);

    var helper: assistant.Assistant = .{ .alloc = alloc, .io = io, .learner = &learner };
    try helper.openCache(cache_path);
    defer helper.closeCache();

    const translate: assistant.Question = .{ .provider = "anthropic", .api_key = "sk-test", .dialog = "食べちゃった" };
    const Prepared = struct { cached: bool, key: []const u8, chat_key: []const u8 = "", chat: []const struct { question: []const u8 } = &.{} };
    out.clearRetainingCapacity();
    try helper.writePrepare(alloc, translate, &out.writer);
    const first = try std.json.parseFromSlice(Prepared, alloc, out.written(), .{ .ignore_unknown_fields = true, .allocate = .alloc_always });
    defer first.deinit();
    try std.testing.expectEqual(@as(usize, 64), first.value.chat_key.len);
    try std.testing.expectEqual(@as(usize, 0), first.value.chat.len);

    // The follow-up goes out with the translation and the question in it.
    out.clearRetainingCapacity();
    try helper.writePrepare(alloc, .{
        .mode = .chat,
        .provider = "anthropic",
        .api_key = "sk-test",
        .dialog = "食べちゃった",
        .translation = "I ate it all.",
        .question = "Why ちゃ?",
    }, &out.writer);
    const sent = try std.json.parseFromSlice(struct { cached: bool, body: []const u8 }, alloc, out.written(), .{ .ignore_unknown_fields = true, .allocate = .alloc_always });
    defer sent.deinit();
    try std.testing.expect(!sent.value.cached);
    try std.testing.expect(std.mem.indexOf(u8, sent.value.body, "Reader asks: Why ちゃ?") != null);

    const body = try anthropicBody(alloc,
        \\{"answer":"ちゃう is a casual てしまう.","points":[{"item":"grammar:te-shimau","category":"conjugation","note":"Done, with regret."}]}
    );
    defer alloc.free(body);
    out.clearRetainingCapacity();
    try helper.writeFinish(alloc, .{
        .mode = .chat,
        .provider = "anthropic",
        .status = 200,
        .body = body,
        .key = "",
        .question = "Why ちゃ?",
        .chat_key = first.value.chat_key,
        .title = "Vol 1",
        .page = 3,
        .block = 2,
        .text = "食べちゃった",
    }, &out.writer);
    try std.testing.expectEqualStrings(
        \\{"answer":"ちゃう is a casual てしまう.","points":[{"item":"grammar:te-shimau","category":"conjugation","note":"Done, with regret."}]}
    , out.written());

    // Logged, and counted like a lookup.
    learner.mutex.lockUncancelable(io);
    const state = learner.model.?.get("grammar:te-shimau").?;
    learner.mutex.unlock(io);
    try std.testing.expectEqual(@as(u32, 1), state.explains);

    // Reopening the translation brings the conversation back.
    out.clearRetainingCapacity();
    try helper.writePrepare(alloc, translate, &out.writer);
    const again = try std.json.parseFromSlice(Prepared, alloc, out.written(), .{ .ignore_unknown_fields = true, .allocate = .alloc_always });
    defer again.deinit();
    try std.testing.expectEqual(@as(usize, 1), again.value.chat.len);
    try std.testing.expectEqualStrings("Why ちゃ?", again.value.chat[0].question);
}

test "a study quiz comes back as choices, and is cached only once it parses" {
    const alloc = std.testing.allocator;
    const io = std.testing.io;
    var scratch: Scratch = .{ .tmp = undefined };
    try scratch.init();
    defer scratch.tmp.cleanup();
    const cache_path = try scratch.join(alloc, "ai-cache.sqlite3");
    defer alloc.free(cache_path);

    var helper: assistant.Assistant = .{ .alloc = alloc, .io = io };
    try helper.openCache(cache_path);
    defer helper.closeCache();

    const q: assistant.Question = .{ .mode = .quiz, .provider = "anthropic", .api_key = "sk-test", .dialog = "食べちゃった", .level = "n4", .unfamiliar = &.{"ちゃった"} };
    var out: std.Io.Writer.Allocating = .init(alloc);
    defer out.deinit();
    try helper.writePrepare(alloc, q, &out.writer);
    const prepared = try std.json.parseFromSlice(struct { cached: bool, key: []const u8, body: []const u8 }, alloc, out.written(), .{ .ignore_unknown_fields = true, .allocate = .alloc_always });
    defer prepared.deinit();
    try std.testing.expect(std.mem.indexOf(u8, prepared.value.body, "Unfamiliar to the reader: ちゃった") != null);

    // Off-format: a failure, and nothing cached.
    const bad = try anthropicBody(alloc, "I ate it all.");
    defer alloc.free(bad);
    out.clearRetainingCapacity();
    try helper.writeFinish(alloc, .{ .mode = .quiz, .provider = "anthropic", .status = 200, .body = bad, .key = prepared.value.key }, &out.writer);
    try std.testing.expect(std.mem.startsWith(u8, out.written(), "{\"failure\":"));

    const good = try anthropicBody(alloc,
        \\{"choices":[{"text":"I ate it all.","correct":true,"tag":"","why":"right"},{"text":"I'm eating.","correct":false,"tag":"grammar:te-shimau","why":"no"}],"points":["grammar:te-shimau"]}
    );
    defer alloc.free(good);
    out.clearRetainingCapacity();
    try helper.writeFinish(alloc, .{ .mode = .quiz, .provider = "anthropic", .status = 200, .body = good, .key = prepared.value.key }, &out.writer);
    const Quiz = struct { quiz: struct { choices: []const struct { text: []const u8, correct: bool, tag: []const u8 }, points: []const []const u8 } };
    const fresh = try std.json.parseFromSlice(Quiz, alloc, out.written(), .{ .ignore_unknown_fields = true, .allocate = .alloc_always });
    defer fresh.deinit();
    try std.testing.expectEqual(@as(usize, 2), fresh.value.quiz.choices.len);

    out.clearRetainingCapacity();
    try helper.writePrepare(alloc, q, &out.writer);
    const cached = try std.json.parseFromSlice(struct { cached: bool, quiz: @FieldType(Quiz, "quiz") }, alloc, out.written(), .{ .ignore_unknown_fields = true, .allocate = .alloc_always });
    defer cached.deinit();
    try std.testing.expect(cached.value.cached);
    try std.testing.expectEqualStrings("grammar:te-shimau", cached.value.quiz.points[0]);
}

test "study records lookups by headword and reason, and scans a bubble's words" {
    const alloc = std.testing.allocator;
    const io = std.testing.io;
    var scratch: Scratch = .{ .tmp = undefined };
    try scratch.init();
    defer scratch.tmp.cleanup();
    const learn_dir = try scratch.join(alloc, "learn");
    defer alloc.free(learn_dir);

    var learner: study.Study = .{ .alloc = alloc, .io = io };
    defer learner.close();
    var out: std.Io.Writer.Allocating = .init(alloc);
    defer out.deinit();

    // No log open: nothing recorded, no error.
    try learner.writeRecord(alloc, .{ .kind = .lookup, .term = "食べる" }, &out.writer);
    try std.testing.expectEqualStrings("{\"recorded\":false}", out.written());

    out.clearRetainingCapacity();
    try learner.writeOpen(.{ .dir = learn_dir, .device = "tablet" }, &out.writer);
    out.clearRetainingCapacity();
    try learner.writeRecord(alloc, .{ .kind = .lookup, .term = "食べる", .reason = "past", .book = "Vol 1", .page = 1 }, &out.writer);
    try std.testing.expectEqualStrings("{\"recorded\":true}", out.written());

    // Written to this device's file, and read back by a fresh open.
    out.clearRetainingCapacity();
    try learner.writeOpen(.{ .dir = learn_dir, .device = "tablet" }, &out.writer);
    try std.testing.expect(std.mem.startsWith(u8, out.written(), "{\"events\":1,\"items\":2,"));

    var lib: dictionaries.Library = .{ .alloc = alloc, .io = io };
    lib.sets.getPtr(.ja).terms = try @import("gw_yomi").dict.openMemory(alloc, &.{
        \\[["猫","ねこ","","n",0,["cat"],1,""],["食べる","たべる","","v1",0,["to eat"],2,""]]
    }, &.{}, null);
    defer lib.sets.getPtr(.ja).terms.?.deinit();
    out.clearRetainingCapacity();
    try learner.writeScan(alloc, &lib, "「猫が食べた」", &out.writer);
    const Scan = struct { tokens: []const struct { start: usize, length: usize, key: []const u8, status: []const u8 } };
    const scan = try std.json.parseFromSlice(Scan, alloc, out.written(), .{});
    defer scan.deinit();
    const t = scan.value.tokens;
    try std.testing.expectEqual(@as(usize, 2), t.len);
    try std.testing.expectEqual(@as(usize, 1), t[0].start);
    try std.testing.expectEqualStrings("unknown", t[0].status);
    try std.testing.expectEqual(@as(usize, 3), t[1].start);
    try std.testing.expectEqual(@as(usize, 3), t[1].length);
    try std.testing.expectEqualStrings("vocab:食べる", t[1].key);
    try std.testing.expectEqualStrings("learning", t[1].status);
}

test "an AI question without a key for a provider that needs one is refused" {
    var helper: assistant.Assistant = .{ .alloc = std.testing.allocator, .io = std.testing.io };
    var out: std.Io.Writer.Allocating = .init(std.testing.allocator);
    defer out.deinit();
    try std.testing.expectError(error.MissingApiKey, helper.writePrepare(std.testing.allocator, .{ .provider = "openai", .dialog = "x" }, &out.writer));
}

test "card fields render as gw-read renders them" {
    const alloc = std.testing.allocator;
    var out: std.Io.Writer.Allocating = .init(alloc);
    defer out.deinit();
    try cards.writeFields(alloc, .{
        .term = "食べる",
        .reading = "たべる",
        .sentence = "今日は何も食べなかった",
        .span_start = 5,
        .span_end = 11,
        .glossary = &.{ "to eat", "to live on" },
        .book = "Demo",
        .page = 3,
        .audio_template = "https://example.com/a?k={term}",
        .fields = &.{
            .{ .field = "Term", .source = "term" },
            .{ .field = "Furigana", .source = "furigana" },
            .{ .field = "Cloze Inside", .source = "cloze_inside" },
            .{ .field = "Meaning", .source = "meaning" },
            .{ .field = "Image", .source = "image" },
            .{ .field = "Nothing", .source = "not-a-source" },
        },
    }, &out.writer);

    const Fields = struct {
        audio_url: []const u8,
        audio_lookup: bool,
        fields: []const struct { field: []const u8, source: []const u8, value: []const u8, preview: []const u8 },
    };
    const parsed = try std.json.parseFromSlice(Fields, alloc, out.written(), .{});
    defer parsed.deinit();
    const f = parsed.value.fields;
    try std.testing.expectEqual(5, f.len);
    try std.testing.expectEqualStrings("食べる", f[0].value);
    try std.testing.expectEqualStrings("食[た]べる", f[1].value);
    try std.testing.expectEqualStrings("食べなかった", f[2].value);
    try std.testing.expectEqualStrings("\u{25e6}  to eat<br>\u{25e6}  to live on", f[3].value);
    try std.testing.expectEqualStrings("", f[4].value);
    try std.testing.expectEqualStrings("https://example.com/a?k=%E9%A3%9F%E3%81%B9%E3%82%8B", parsed.value.audio_url);
}

test "the crop box starts around the bubble and stays on the page when dragged" {
    const box = cards.initialBox(.{ .x = 400, .y = 600, .w = 100, .h = 200 }, 1000, 1500);
    try std.testing.expect(box.x <= 400 and box.y <= 600);
    try std.testing.expect(box.x + box.w >= 500 and box.y + box.h >= 800);

    const moved = cards.dragBox(box, .move, 5000, 0, 1000, 1500);
    try std.testing.expectEqual(1000, moved.x + moved.w);
    try std.testing.expectEqual(@import("gw_yomi").crop.Handle.move, cards.handleAt(box, box.x + @divTrunc(box.w, 2), box.y + @divTrunc(box.h, 2), 10));
}

test "defaults name gw-read's note type and the HTTP providers" {
    var out: std.Io.Writer.Allocating = .init(std.testing.allocator);
    defer out.deinit();
    try cards.writeDefaults(&out.writer);
    try std.testing.expect(std.mem.indexOf(u8, out.written(), "\"model\":\"jidoujisho Kinomoto\"") != null);
    try std.testing.expect(std.mem.indexOf(u8, out.written(), "\"id\":\"anthropic\"") != null);
    try std.testing.expect(std.mem.indexOf(u8, out.written(), "claude_code") == null);
}

test "bookmarks are kept per book file name, one per bubble" {
    const alloc = std.testing.allocator;
    var scratch: Scratch = .{ .tmp = undefined };
    try scratch.init();
    defer scratch.tmp.cleanup();
    const db_path = try scratch.join(alloc, "wns-reader.sqlite3");
    defer alloc.free(db_path);

    var store: bookmarks.Store = .{ .alloc = alloc, .io = std.testing.io };
    try store.open(db_path);

    var out: std.Io.Writer.Allocating = .init(alloc);
    defer out.deinit();
    try store.writeSave(.{ .book = "/sdcard/Manga/A/Vol1.cbz", .page = 4, .block = 2, .text = "お腹がすいた" }, &out.writer);
    const Saved = struct { id: i64 };
    const first = try std.json.parseFromSlice(Saved, alloc, out.written(), .{});
    defer first.deinit();

    // The same bubble again: its word is updated, not a second bookmark.
    out.clearRetainingCapacity();
    try store.writeSave(.{ .book = "/sdcard/Manga/A/Vol1.cbz", .page = 4, .block = 2, .text = "お腹がすいた", .word = "空く", .word_start = 3 }, &out.writer);
    const again = try std.json.parseFromSlice(Saved, alloc, out.written(), .{});
    defer again.deinit();
    try std.testing.expectEqual(first.value.id, again.value.id);

    out.clearRetainingCapacity();
    try store.writeSave(.{ .book = "/sdcard/Manga/A/Vol1.cbz", .page = 1, .block = 0, .text = "𠮷野家" }, &out.writer);
    out.clearRetainingCapacity();
    try store.writeSave(.{ .book = "/sdcard/Manga/A/Vol2.cbz", .page = 0, .block = 0, .text = "x" }, &out.writer);

    // Closed and reopened, and the book moved to another folder.
    store.close();
    try store.open(db_path);
    defer store.close();
    out.clearRetainingCapacity();
    try store.writeList(.{ .book = "/sdcard/Manga/Moved/Vol1.cbz" }, &out.writer);
    const List = struct { bookmarks: []const struct { id: i64, page: i64, block: i64, text: []const u8, word: []const u8, word_start: i64 } };
    const list = try std.json.parseFromSlice(List, alloc, out.written(), .{});
    defer list.deinit();
    const marks = list.value.bookmarks;
    try std.testing.expectEqual(2, marks.len);
    try std.testing.expectEqual(1, marks[0].page);
    try std.testing.expectEqualStrings("𠮷野家", marks[0].text);
    try std.testing.expectEqual(4, marks[1].page);
    try std.testing.expectEqualStrings("空く", marks[1].word);
    try std.testing.expectEqual(3, marks[1].word_start);

    out.clearRetainingCapacity();
    try store.writeDelete(.{ .id = marks[1].id }, &out.writer);
    out.clearRetainingCapacity();
    try store.writeList(.{ .book = "Vol1.cbz" }, &out.writer);
    const after = try std.json.parseFromSlice(List, alloc, out.written(), .{});
    defer after.deinit();
    try std.testing.expectEqual(1, after.value.bookmarks.len);
}

test "bookmarks without an open database say so" {
    var store: bookmarks.Store = .{ .alloc = std.testing.allocator, .io = std.testing.io };
    var out: std.Io.Writer.Allocating = .init(std.testing.allocator);
    defer out.deinit();
    try std.testing.expectError(error.NoDatabase, store.writeList(.{ .book = "x.cbz" }, &out.writer));
}

test "an epub opens with its title, spine and TOC, and serves its files" {
    const io = std.testing.io;
    const alloc = std.testing.allocator;
    var scratch: Scratch = .{ .tmp = undefined };
    try scratch.init();
    defer scratch.tmp.cleanup();
    try scratch.tmp.dir.writeFile(io, .{ .sub_path = "neko.epub", .data = mini_epub });
    const path = try scratch.join(alloc, "neko.epub");
    defer alloc.free(path);

    const book = try ebook.Ebook.open(alloc, io, path);
    defer book.close();
    var out: std.Io.Writer.Allocating = .init(alloc);
    defer out.deinit();
    try book.writeInfo(7, &out.writer);

    const Info = struct {
        book: i32,
        title: []const u8,
        direction: []const u8,
        detected: ?[]const u8,
        spine: []const struct { path: []const u8, linear: bool },
        toc: []const struct { title: []const u8, spine: i64 },
    };
    const info = try std.json.parseFromSlice(Info, alloc, out.written(), .{ .ignore_unknown_fields = true });
    defer info.deinit();
    try std.testing.expectEqual(7, info.value.book);
    try std.testing.expectEqualStrings("吾輩は猫である（抄）", info.value.title);
    try std.testing.expectEqualStrings("rtl", info.value.direction);
    try std.testing.expectEqualStrings("ja", info.value.detected.?);
    try std.testing.expectEqual(2, info.value.spine.len);
    try std.testing.expectEqualStrings("OEBPS/Text/ch01.xhtml", info.value.spine[0].path);
    try std.testing.expectEqual(2, info.value.toc.len);
    try std.testing.expectEqual(1, info.value.toc[1].spine);

    const css = try book.read(alloc, "OEBPS/Styles/style.css");
    defer alloc.free(css);
    try std.testing.expect(std.mem.indexOf(u8, css, "vertical-rl") != null);
    try std.testing.expectEqualStrings("text/css", book.mediaType("OEBPS/Styles/style.css"));
    try std.testing.expectError(error.FileNotFound, book.read(alloc, "OEBPS/none.css"));
}

test "the library lists epubs as their own kind" {
    try std.testing.expect(library.isEpubName("Neko.EPUB"));
    try std.testing.expect(!library.isEpubName("Neko.epub.zip"));
}

test "paragraphs from the page come back as sentence spans" {
    const alloc = std.testing.allocator;
    var out: std.Io.Writer.Allocating = .init(alloc);
    defer out.deinit();
    try ebook.writeSentences(alloc, .{ .blocks = &.{ "　吾輩は猫である。名前はまだ無い。", "「さあ」" } }, &out.writer);
    try std.testing.expectEqualStrings(
        \\{"sentences":[{"block":0,"start":1,"end":9},{"block":0,"start":9,"end":17},{"block":1,"start":0,"end":4}]}
    , out.written());
}

test "a card selection's AI definition comes back and is then answered from the cache" {
    const alloc = std.testing.allocator;
    const io = std.testing.io;
    var scratch: Scratch = .{ .tmp = undefined };
    try scratch.init();
    defer scratch.tmp.cleanup();
    const cache_path = try scratch.join(alloc, "ai-cache.sqlite3");
    defer alloc.free(cache_path);

    var helper: assistant.Assistant = .{ .alloc = alloc, .io = io };
    try helper.openCache(cache_path);
    defer helper.closeCache();

    const q: assistant.Question = .{ .mode = .define, .provider = "anthropic", .api_key = "sk-test", .dialog = "名の売れた医者だ", .question = "名の売れた" };
    var out: std.Io.Writer.Allocating = .init(alloc);
    defer out.deinit();
    try helper.writePrepare(alloc, q, &out.writer);
    const prepared = try std.json.parseFromSlice(struct { cached: bool, key: []const u8, body: []const u8 }, alloc, out.written(), .{ .ignore_unknown_fields = true, .allocate = .alloc_always });
    defer prepared.deinit();
    try std.testing.expect(!prepared.value.cached);
    try std.testing.expect(std.mem.indexOf(u8, prepared.value.body, "Expression: 名の売れた") != null);

    const good = try anthropicBody(alloc,
        \\{"reading":"なのうれた","meaning":"well-known","form":"名の売れる"}
    );
    defer alloc.free(good);
    out.clearRetainingCapacity();
    try helper.writeFinish(alloc, .{ .mode = .define, .provider = "anthropic", .status = 200, .body = good, .key = prepared.value.key }, &out.writer);
    try std.testing.expectEqualStrings(
        \\{"definition":{"reading":"なのうれた","meaning":"well-known","form":"名の売れる","grammar":""}}
    , out.written());

    out.clearRetainingCapacity();
    try helper.writePrepare(alloc, q, &out.writer);
    const cached = try std.json.parseFromSlice(struct { cached: bool, definition: struct { meaning: []const u8 } }, alloc, out.written(), .{ .ignore_unknown_fields = true, .allocate = .alloc_always });
    defer cached.deinit();
    try std.testing.expect(cached.value.cached);
    try std.testing.expectEqualStrings("well-known", cached.value.definition.meaning);
}

// ---- German, French, Spanish ------------------------------------------------

fn installZipAs(alloc: std.mem.Allocator, io: std.Io, scratch: *const Scratch, name: []const u8, bytes: []const u8, root: []const u8, language: dictionaries.Language) !void {
    try scratch.tmp.dir.writeFile(io, .{ .sub_path = name, .data = bytes });
    const zip = try scratch.join(alloc, name);
    defer alloc.free(zip);
    const inst = try dictionaries.Install.begin(alloc, io, zip, root, language);
    defer inst.deinit();
    var steps: usize = 0;
    while (inst.phase != .done) : (steps += 1) {
        try inst.step();
        try std.testing.expect(steps < 100);
    }
}

test "a German dictionary installs beside Japanese's and looks up from the tapped word's start" {
    const alloc = std.testing.allocator;
    const io = std.testing.io;
    var scratch: Scratch = .{ .tmp = undefined };
    try scratch.init();
    defer scratch.tmp.cleanup();
    const root = try scratch.join(alloc, "dictionaries");
    defer alloc.free(root);

    try installZipAs(alloc, io, &scratch, "mini-dict.zip", mini_dict_zip, root, .ja);
    try installZipAs(alloc, io, &scratch, "mini-de.zip", mini_de_zip, root, .de);
    var root_dir = try std.Io.Dir.cwd().openDir(io, root, .{});
    defer root_dir.close(io);
    try root_dir.access(io, "terms/index.sqlite3", .{});
    try root_dir.access(io, "de/terms/index.sqlite3", .{});

    var lib: dictionaries.Library = .{ .alloc = alloc, .io = io };
    defer lib.closeAll();
    lib.reopen(root, .ja, .rank);
    lib.reopen(root, .de, .rank);

    // Codepoint 5 is the "g" of "fängt": the lookup starts at the "f"
    // (codepoint 3), and the prefix at the end of the clause is found.
    var out: std.Io.Writer.Allocating = .init(alloc);
    defer out.deinit();
    try lib.writeLookup(alloc, .de, "Er fängt morgen an.", 5, &out.writer);
    const parsed = try std.json.parseFromSlice(LookupResult, alloc, out.written(), .{});
    defer parsed.deinit();
    try std.testing.expectEqual(3, parsed.value.start);
    try std.testing.expectEqualStrings("anfangen", parsed.value.groups[0].term);
    try std.testing.expectEqual("fängt morgen an".len - 1, parsed.value.groups[0].length);
    try std.testing.expectEqualStrings("fangen", parsed.value.groups[1].term);
    try std.testing.expectEqualStrings("fangen (class 7 strong, past tense fing)", parsed.value.groups[1].headline);

    // Each language only searches its own.
    out.clearRetainingCapacity();
    try lib.writeLookup(alloc, .ja, "Häuser", 0, &out.writer);
    try std.testing.expectEqualStrings("{\"found\":false}", out.written());
    out.clearRetainingCapacity();
    try lib.writeLookup(alloc, .fr, "Häuser", 0, &out.writer);
    try std.testing.expectEqualStrings("{\"found\":false,\"no_dictionary\":true}", out.written());

    out.clearRetainingCapacity();
    try lib.writeStatus(.de, &out.writer);
    try std.testing.expectEqualStrings(
        \\{"language":"de","terms":{"installed":true,"title":"Mini German"},"frequency":{"installed":false,"title":""},"order":"rank"}
    , out.written());
}

test "a dictionary for another language is refused" {
    const alloc = std.testing.allocator;
    const io = std.testing.io;
    var scratch: Scratch = .{ .tmp = undefined };
    try scratch.init();
    defer scratch.tmp.cleanup();
    const root = try scratch.join(alloc, "dictionaries");
    defer alloc.free(root);
    try std.testing.expectError(error.DictionaryIsForAnotherLanguage, installZipAs(alloc, io, &scratch, "mini-de.zip", mini_de_zip, root, .fr));
}

test "German paragraphs split by German rules" {
    const alloc = std.testing.allocator;
    var out: std.Io.Writer.Allocating = .init(alloc);
    defer out.deinit();
    try ebook.writeSentences(alloc, .{ .blocks = &.{"Er kam am 3. Mai. Dann ging er."}, .language = "de" }, &out.writer);
    try std.testing.expectEqualStrings(
        \\{"sentences":[{"block":0,"start":0,"end":17},{"block":0,"start":18,"end":31}]}
    , out.written());
}

test "a Wiktionary audio answer gives the word's recording" {
    const alloc = std.testing.allocator;
    var out: std.Io.Writer.Allocating = .init(alloc);
    defer out.deinit();
    try cards.writeAudioPick(alloc, .{
        .language = "de",
        .term = "Haus",
        .body =
        \\{"query":{"pages":[{"title":"Haus","images":[{"title":"File:De-Haus.ogg"},{"title":"File:Haus.jpg"}]}]}}
        ,
    }, &out.writer);
    try std.testing.expectEqualStrings(
        \\{"url":"https://upload.wikimedia.org/wikipedia/commons/7/7e/De-Haus.ogg"}
    , out.written());

    var card: std.Io.Writer.Allocating = .init(alloc);
    defer card.deinit();
    try cards.writeFields(alloc, .{
        .term = "Haus",
        .sentence = "Das Haus.",
        .audio_template = "wiktionary",
        .grammar = "Haus n",
        .fields = &.{ .{ .field = "Reading", .source = "grammar" }, .{ .field = "Term Audio", .source = "audio" } },
    }, &card.writer);
    try std.testing.expect(std.mem.indexOf(u8, card.written(), "\"audio_lookup\":true") != null);
    try std.testing.expect(std.mem.indexOf(u8, card.written(), "\"value\":\"Haus n\"") != null);
}

test "an AI question about a German sentence names German" {
    const alloc = std.testing.allocator;
    var helper: assistant.Assistant = .{ .alloc = alloc, .io = std.testing.io };
    var out: std.Io.Writer.Allocating = .init(alloc);
    defer out.deinit();
    try helper.writePrepare(alloc, .{ .provider = "anthropic", .api_key = "sk-test", .dialog = "Er fängt an.", .medium = "novel", .language = "de" }, &out.writer);
    try std.testing.expect(std.mem.indexOf(u8, out.written(), "read a German novel") != null);
    try std.testing.expect(std.mem.indexOf(u8, out.written(), "CEFR B1) German learner") != null);
}
