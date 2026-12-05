// Copyright (c) 2026 Jeff DeWall
// SPDX-License-Identifier: GPL-3.0-or-later

//! An open EPUB as the ebook screen sees it: gw-yomi's `epub.Epub`
//! behind a mutex, its package as JSON, and its files' bytes for the
//! WebView.
//!
//! **The WebView draws the book.** Kotlin serves every request the page
//! makes (chapters, CSS, images, fonts) from `read`, so the book's own
//! styling, vertical writing and ruby render as the publisher meant.
//! Nothing here touches the XHTML.
//!
//! **Sentences come from what's drawn.** The page script collects the
//! text of each paragraph as the WebView laid it out (ruby readings left
//! out) and sends it back; `writeSentences` runs gw-yomi's splitter over
//! those paragraphs. Splitting the DOM's text rather than re-parsing the
//! XHTML here means the offsets the script maps taps and highlights with
//! are the ones the sentences were cut on, whatever the browser did.

const std = @import("std");
const yomi = @import("gw_yomi");
const epub = yomi.epub;
const sentences = yomi.sentences;

pub const Ebook = struct {
    alloc: std.mem.Allocator,
    io: std.Io,
    mutex: std.Io.Mutex = .init,
    book: *epub.Epub,
    path: []u8,

    pub fn open(alloc: std.mem.Allocator, io: std.Io, path: []const u8) !*Ebook {
        const book = try epub.Epub.open(alloc, io, path);
        errdefer book.deinit();
        const self = try alloc.create(Ebook);
        errdefer alloc.destroy(self);
        self.* = .{ .alloc = alloc, .io = io, .book = book, .path = try alloc.dupe(u8, path) };
        return self;
    }

    pub fn close(self: *Ebook) void {
        self.book.deinit();
        self.alloc.free(self.path);
        self.alloc.destroy(self);
    }

    /// `{book: id, title, author, language, detected, direction, cover,
    /// spine: [{path, linear}], toc: [{title, path, fragment, depth, spine}]}`.
    /// `language` is the package's `dc:language` as written; `detected` is
    /// the language the opening chapters' text reads as (`detectLanguage`),
    /// a code or null. `direction` is "rtl", "ltr" or "default"; a TOC
    /// entry's `spine` is the spine index its file is at, or -1 for one
    /// outside the spine.
    pub fn writeInfo(self: *Ebook, id: i32, w: *std.Io.Writer) !void {
        const detected = self.detectLanguage();
        self.mutex.lockUncancelable(self.io);
        defer self.mutex.unlock(self.io);
        const pkg = self.book.package;

        var s: std.json.Stringify = .{ .writer = w };
        try s.beginObject();
        try s.objectField("book");
        try s.write(id);
        try s.objectField("title");
        try s.write(if (pkg.title.len > 0) pkg.title else fileTitle(self.path));
        try s.objectField("author");
        try s.write(pkg.author);
        try s.objectField("language");
        try s.write(pkg.language);
        try s.objectField("detected");
        try s.write(if (detected) |l| l.code() else null);
        try s.objectField("direction");
        try s.write(@tagName(pkg.direction));
        try s.objectField("cover");
        try s.write(pkg.cover);
        try s.objectField("spine");
        try s.write(pkg.spine);
        try s.objectField("toc");
        try s.beginArray();
        for (self.book.toc) |t| {
            const spine: i64 = if (pkg.spineIndex(t.path)) |i| @intCast(i) else -1;
            try s.write(.{ .title = t.title, .path = t.path, .fragment = t.fragment, .depth = t.depth, .spine = spine });
        }
        try s.endArray();
        try s.endObject();
    }

    /// How much text `detectLanguage` gathers before deciding.
    const detect_bytes: usize = 8 * 1024;

    /// The language of the book's text as gw-yomi's `lang.detect` reads
    /// it, from the opening spine items (title pages are short, so it
    /// keeps going until it has a few KB of prose), or null when it can't
    /// tell. The package's own `dc:language` is often wrong ("en" on
    /// everything a converter touched), so this is what Kotlin checks it
    /// against.
    pub fn detectLanguage(self: *Ebook) ?yomi.lang.Language {
        self.mutex.lockUncancelable(self.io);
        defer self.mutex.unlock(self.io);
        var arena: std.heap.ArenaAllocator = .init(self.alloc);
        defer arena.deinit();
        const a = arena.allocator();
        var text: std.ArrayList(u8) = .empty;
        for (self.book.package.spine) |item| {
            if (text.items.len >= detect_bytes) break;
            const src = self.book.read(a, item.path) catch continue;
            const blocks = epub.textBlocks(a, src) catch continue;
            for (blocks) |b| {
                text.appendSlice(a, b) catch return null;
                text.append(a, '\n') catch return null;
            }
        }
        return yomi.lang.detect(text.items);
    }

    /// The bytes of the file at zip path `path`. Caller owns them.
    pub fn read(self: *Ebook, alloc: std.mem.Allocator, path: []const u8) ![]u8 {
        self.mutex.lockUncancelable(self.io);
        defer self.mutex.unlock(self.io);
        return self.book.read(alloc, path);
    }

    /// The media type to serve `path` with.
    pub fn mediaType(self: *Ebook, path: []const u8) []const u8 {
        self.mutex.lockUncancelable(self.io);
        defer self.mutex.unlock(self.io);
        return self.book.mediaType(path);
    }
};

/// The file name without its extension: the title of a book whose
/// package doesn't give one.
fn fileTitle(path: []const u8) []const u8 {
    const base = std.fs.path.basename(path);
    const ext = std.fs.path.extension(base);
    return base[0 .. base.len - ext.len];
}

/// `splitSentences({blocks: [text...], language})`.
pub const SplitInput = struct {
    blocks: []const []const u8,
    /// The book's language code; its sentence rules (gw-yomi's
    /// `sentences.splitIn`).
    language: []const u8 = "ja",
};

/// `in`'s paragraphs as sentences: `{sentences: [{block, start, end}]}`,
/// offsets in codepoints, `end` exclusive.
pub fn writeSentences(alloc: std.mem.Allocator, in: SplitInput, w: *std.Io.Writer) !void {
    const language = yomi.lang.Language.parse(in.language) orelse .ja;
    const found = try sentences.splitIn(alloc, language, in.blocks);
    defer alloc.free(found);
    var s: std.json.Stringify = .{ .writer = w };
    try s.write(.{ .sentences = found });
}
