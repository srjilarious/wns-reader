// Copyright (c) 2026 Jeff DeWall
// SPDX-License-Identifier: GPL-3.0-or-later

//! Study mode's learner log and model: gw-yomi's `learn`, as gw-read
//! uses it (glyphwire's read/study.zig), behind the JNI.
//!
//! **Same log as gw-read.** One `events-<device>.jsonl` per device in the
//! log directory, every device's file read on open. With the directory
//! in shared storage (/sdcard/wns-reader/learn by default) Syncthing can
//! carry it to and from the laptop's `learn_dir`, and a lookup on the
//! tablet counts on the laptop too.
//!
//! Kotlin sends events with only what it knows -- a headword, a
//! deinflection reason, a quiz pick -- and `writeRecord` turns them into
//! gw-yomi's item keys, stamps them and appends them. `writeScan` splits
//! a bubble into dictionary forms and says how each shows, for study
//! mode's underlines. Offsets cross in codepoints, as for lookups.
//!
//! **One log per language.** Kotlin opens the log of the book's language
//! (Japanese's in the log folder itself, where gw-read's `learn_dir`
//! reads it; the others' in a subfolder named for the language), so a
//! German word never counts towards Japanese and each language has its
//! own `events-<device>.jsonl`.

const std = @import("std");
const yomi = @import("gw_yomi");
const learn = yomi.learn;
const dictionaries = @import("dictionaries.zig");

pub const Open = struct {
    dir: []const u8,
    device: []const u8,
    /// "none", "n5" .. "n1", "a1" .. "c2".
    level: []const u8 = "none",
    /// The language the log is for: which dictionaries `writeScan` reads.
    language: []const u8 = "ja",
};

/// One event as Kotlin sends it. `term` and `reason` are what a lookup
/// panel has to hand; they become `item` and `grammar` here so the keys
/// are made exactly as gw-read makes them.
pub const Record = struct {
    kind: learn.Kind,
    /// A dictionary headword: `item` becomes `vocab:<term>`.
    term: ?[]const u8 = null,
    /// A lookup's deinflection reasons ("past, negative"): `grammar`.
    reason: ?[]const u8 = null,
    /// An item key used as it is, when there is no `term`.
    item: ?[]const u8 = null,
    known: ?bool = null,
    correct: ?bool = null,
    tags: ?[]const []const u8 = null,
    items: ?[]const []const u8 = null,
    category: ?[]const u8 = null,
    note: ?[]const u8 = null,
    book: ?[]const u8 = null,
    page: ?u32 = null,
    block: ?u32 = null,
    text: ?[]const u8 = null,
};

/// The open log and the model folded from it. Kotlin calls in from
/// several threads (a scan while a reply is being recorded), so every
/// use goes through `mutex`.
pub const Study = struct {
    alloc: std.mem.Allocator,
    io: std.Io,
    mutex: std.Io.Mutex = .init,
    log: ?learn.Log = null,
    model: ?learn.Model = null,
    language: yomi.lang.Language = .ja,

    /// Opens the log in `o.dir` (creating it on the first append) and
    /// folds every device's events into a fresh model. Replaces what was
    /// open. Writes `{events, items, file}`.
    pub fn writeOpen(self: *Study, o: Open, w: *std.Io.Writer) !void {
        const level = learn.Level.parse(o.level) orelse .none;
        var log = try learn.Log.init(self.alloc, self.io, o.dir, o.device);
        errdefer log.deinit();
        var model = learn.Model.init(self.alloc, level);
        errdefer model.deinit();
        {
            var arena: std.heap.ArenaAllocator = .init(self.alloc);
            defer arena.deinit();
            for (try learn.loadDir(arena.allocator(), self.io, o.dir)) |ev| try model.apply(ev);
        }

        self.mutex.lockUncancelable(self.io);
        defer self.mutex.unlock(self.io);
        self.closeLocked();
        self.log = log;
        self.model = model;
        self.language = yomi.lang.Language.parse(o.language) orelse .ja;
        var s: std.json.Stringify = .{ .writer = w };
        try s.write(.{ .events = model.events, .items = model.items.count(), .file = log.path, .language = self.language.code() });
    }

    pub fn close(self: *Study) void {
        self.mutex.lockUncancelable(self.io);
        defer self.mutex.unlock(self.io);
        self.closeLocked();
    }

    fn closeLocked(self: *Study) void {
        if (self.model) |*m| m.deinit();
        if (self.log) |*l| l.deinit();
        self.model = null;
        self.log = null;
    }

    /// Stamps `ev` (id, time, device), appends it to this device's file
    /// and folds it into the model. A no-op with no log open, so callers
    /// needn't check whether study is on.
    pub fn record(self: *Study, ev: learn.Event) !void {
        self.mutex.lockUncancelable(self.io);
        defer self.mutex.unlock(self.io);
        const log = &(self.log orelse return);
        var e = ev;
        var id_buf: [33]u8 = undefined;
        e.ts = log.now();
        e.id = log.newId(&id_buf, e.ts);
        e.device = log.device;
        try log.append(e);
        if (self.model) |*m| try m.apply(e);
    }

    /// `r` turned into an event and recorded. Writes `{recorded}`: false
    /// when no log is open.
    pub fn writeRecord(self: *Study, alloc: std.mem.Allocator, r: Record, w: *std.Io.Writer) !void {
        var arena: std.heap.ArenaAllocator = .init(alloc);
        defer arena.deinit();
        const a = arena.allocator();

        const item: ?[]const u8 = if (r.term) |t| try learn.vocabKey(a, t) else r.item;
        const grammar: ?[]const []const u8 = if (r.reason != null) blk: {
            const keys = try learn.reasonKeys(a, r.reason);
            break :blk keys;
        } else null;
        const open = blk: {
            self.mutex.lockUncancelable(self.io);
            defer self.mutex.unlock(self.io);
            break :blk self.log != null;
        };
        try self.record(.{
            .id = "",
            .ts = 0,
            .device = "",
            .kind = r.kind,
            .item = item,
            .grammar = grammar,
            .known = r.known,
            .correct = r.correct,
            .tags = r.tags,
            .items = r.items,
            .category = r.category,
            .note = r.note,
            .book = r.book,
            .page = r.page,
            .block = r.block,
            .text = r.text,
        });
        var s: std.json.Stringify = .{ .writer = w };
        try s.write(.{ .recorded = open });
    }

    /// The words of `text` and how each shows:
    /// `{tokens: [{start, length, key, status}]}`, offsets in codepoints,
    /// `status` one of "unknown", "learning", "known". Read with the open
    /// log's language's dictionaries. Empty with no dictionary or no log
    /// open.
    pub fn writeScan(self: *Study, alloc: std.mem.Allocator, lib: *dictionaries.Library, text: []const u8, w: *std.Io.Writer) !void {
        const language = blk: {
            self.mutex.lockUncancelable(self.io);
            defer self.mutex.unlock(self.io);
            break :blk self.language;
        };
        const tokens = try lib.scan(alloc, language, text);
        defer learn.freeTokens(alloc, tokens);
        const order = lib.frequencyOrder(language);

        self.mutex.lockUncancelable(self.io);
        defer self.mutex.unlock(self.io);
        var s: std.json.Stringify = .{ .writer = w };
        try s.beginObject();
        try s.objectField("tokens");
        try s.beginArray();
        if (self.model) |*m| for (tokens) |t| {
            const start = std.unicode.utf8CountCodepoints(text[0..t.start]) catch t.start;
            const length = std.unicode.utf8CountCodepoints(text[t.start..][0..t.len]) catch t.len;
            try s.write(.{
                .start = start,
                .length = length,
                .key = t.key,
                .status = @tagName(m.status(t.key, t.frequency, order)),
            });
        };
        try s.endArray();
        try s.endObject();
    }

    /// The `n` items giving the most trouble, worst first:
    /// `{items: [{key, lookups, explains, wrong, correct, cards}]}`.
    pub fn writeWeakest(self: *Study, alloc: std.mem.Allocator, n: usize, w: *std.Io.Writer) !void {
        self.mutex.lockUncancelable(self.io);
        defer self.mutex.unlock(self.io);
        var s: std.json.Stringify = .{ .writer = w };
        try s.beginObject();
        try s.objectField("items");
        try s.beginArray();
        if (self.model) |*m| {
            const weak = try m.weakest(alloc, n);
            defer alloc.free(weak);
            for (weak) |it| try s.write(.{
                .key = it.key,
                .lookups = it.state.lookups,
                .explains = it.state.explains,
                .wrong = it.state.wrong,
                .correct = it.state.correct,
                .cards = it.state.cards,
            });
        }
        try s.endArray();
        try s.endObject();
    }
};
