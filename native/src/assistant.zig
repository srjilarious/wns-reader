// Copyright (c) 2026 Jeff DeWall
// SPDX-License-Identifier: GPL-3.0-or-later

//! Asking an AI about a bubble: gw-yomi's `ai` builds the request and
//! reads the reply, its `ai_cache` remembers answers, and Kotlin does the
//! HTTP in between (OkHttp, so leaving the panel cancels the call).
//!
//! The round trip is two calls:
//!
//! 1. `writePrepare` turns the panel's question into a prompt and either
//!    answers it from the cache or hands back the exact request to send:
//!    URL, headers (gw-yomi's `requestHeaders`, the same ones gw-read
//!    sends) and body.
//! 2. `writeFinish` parses what came back, cleans it up for display
//!    (`ai.plainText`) and caches it under the key from step 1.
//!
//! **Three kinds of question** (`Mode`), all through those two calls:
//!
//! - `translate`: the translation and notes. Its prepare also hands back
//!   `chat_key` and the follow-up conversation cached for it, if any.
//! - `define`: the card editor's reading and meaning for a selection the
//!   dictionary doesn't have (gw-yomi's `define`); `question` is the
//!   selection and `dialog` its bubble or sentence. Cached once it parses.
//! - `quiz`: study mode's guess-first question (gw-yomi's `quiz`). The
//!   reply is parsed, shuffled and handed back as choices; it is cached
//!   only once it parses, so a reply that broke the format is asked for
//!   again rather than served forever.
//! - `chat`: a follow-up question about the translation (gw-yomi's
//!   `chat`). Never answered from the cache, since the same question can
//!   deserve a fresh answer; the reply is appended to the conversation
//!   cached under `chat_key`, and each point it explains goes into the
//!   learner log (study.zig) as an `explain` event.
//!
//! Same prompts, same key derivation and same cache table as gw-read, so
//! a cache file could be shared between the two.

const std = @import("std");
const yomi = @import("gw_yomi");
const ai = yomi.ai;
const ai_cache = yomi.ai_cache;
const quiz = yomi.quiz;
const define = yomi.define;
const chat = yomi.chat;
const learn = yomi.learn;
const study = @import("study.zig");

pub const Mode = enum { translate, quiz, chat, define };

/// What the panel asks. Mirrors the settings screen plus the bubble.
pub const Question = struct {
    mode: Mode = .translate,
    provider: []const u8,
    /// Empty means the provider's default.
    model: []const u8 = "",
    /// Empty means the provider's default.
    endpoint: []const u8 = "",
    api_key: ?[]const u8 = null,
    /// Empty means the language's `ai.defaultStyle`.
    style: []const u8 = "",
    /// The book's language code ("ja", "de", "fr", "es"): which language
    /// the prompts name.
    language: []const u8 = "ja",
    dialog: []const u8,
    /// "manga" (an OCR'd bubble, the default) or "novel" (a sentence of an
    /// EPUB, with `page` its chapter): see gw-yomi's `ai.Medium`.
    medium: []const u8 = "manga",
    previous: ?[]const u8 = null,
    next: ?[]const u8 = null,
    highlight: ?[]const u8 = null,
    title: ?[]const u8 = null,
    page: ?usize = null,
    /// False to ask again even when the cache has an answer.
    use_cache: bool = true,

    /// `quiz`, `chat`, `define`: the reader's level, "none", "n5" .. "n1"
    /// (JLPT) or "a1" .. "c2" (CEFR).
    level: []const u8 = "none",
    /// `quiz`: the words in the bubble the learner model calls new or
    /// shaky, as written in the bubble.
    unfamiliar: []const []const u8 = &.{},

    /// `chat`: the translation being asked about, as it was shown.
    translation: []const u8 = "",
    /// `chat`: the conversation so far, oldest first.
    history: []const chat.Turn = &.{},
    /// `chat`: the new question. `define`: the selection to define.
    question: []const u8 = "",
};

/// What `writeFinish` needs back to parse and cache the reply.
pub const Reply = struct {
    mode: Mode = .translate,
    provider: []const u8,
    model: []const u8 = "",
    status: u16,
    body: []const u8,
    key: []const u8,
    title: []const u8 = "",
    page: usize = 0,
    highlight: []const u8 = "",
    /// `chat`: the question that was asked, and where the conversation is
    /// cached (`chat_key` from the translation's prepare).
    question: []const u8 = "",
    chat_key: []const u8 = "",
    /// `chat`: the bubble, for the `explain` events.
    block: ?u32 = null,
    text: []const u8 = "",
};

pub const Assistant = struct {
    alloc: std.mem.Allocator,
    io: std.Io,
    mutex: std.Io.Mutex = .init,
    cache: ?ai_cache.Cache = null,
    /// Where a chat reply's points are logged. Null leaves them unlogged.
    learner: ?*study.Study = null,

    /// Opens (creating if needed) the answer cache at `path`. Without one,
    /// every question goes to the network.
    pub fn openCache(self: *Assistant, path: []const u8) !void {
        self.mutex.lockUncancelable(self.io);
        defer self.mutex.unlock(self.io);
        if (self.cache) |*c| c.close();
        self.cache = null;
        const z = try self.alloc.dupeSentinel(u8, path, 0);
        defer self.alloc.free(z);
        self.cache = try ai_cache.Cache.open(z);
    }

    pub fn closeCache(self: *Assistant) void {
        self.mutex.lockUncancelable(self.io);
        defer self.mutex.unlock(self.io);
        if (self.cache) |*c| c.close();
        self.cache = null;
    }

    /// From the cache: `{cached: true, key, answer}` (`translate`) or
    /// `{cached: true, key, quiz: {choices, points}}` (`quiz`). Otherwise
    /// `{cached: false, key, url, headers: [{name, value, secret}], body}`
    /// for Kotlin to send. A `translate` reply also carries `chat_key` and
    /// `chat`, the follow-up turns cached for it (often none).
    pub fn writePrepare(self: *Assistant, alloc: std.mem.Allocator, q: Question, w: *std.Io.Writer) !void {
        const provider = ai.Provider.parse(q.provider) orelse return error.UnknownProvider;
        // The `claude` CLI isn't there on Android.
        if (provider == .claude_code) return error.NotAnHttpProvider;
        const model = if (q.model.len > 0) q.model else provider.defaultModel();
        const endpoint = if (q.endpoint.len > 0) q.endpoint else provider.defaultEndpoint();
        if (provider.needsKey() and (q.api_key == null or q.api_key.?.len == 0)) return error.MissingApiKey;
        const level = learn.Level.parse(q.level) orelse .none;
        const language = yomi.lang.Language.parse(q.language) orelse .ja;

        const prompt = switch (q.mode) {
            .translate => try ai.buildPrompt(alloc, if (q.style.len > 0) q.style else ai.defaultStyle(language), .{
                .dialog = q.dialog,
                .medium = ai.Medium.parse(q.medium),
                .language = language,
                .highlight = q.highlight,
                .previous = q.previous,
                .next = q.next,
                .title = q.title,
                .page = q.page,
            }),
            .quiz => try quiz.buildPrompt(alloc, .{
                .dialog = q.dialog,
                .medium = ai.Medium.parse(q.medium),
                .language = language,
                .previous = q.previous,
                .next = q.next,
                .level = level,
                .unfamiliar = q.unfamiliar,
            }),
            .define => try define.buildPrompt(alloc, .{
                .text = q.question,
                .sentence = q.dialog,
                .medium = ai.Medium.parse(q.medium),
                .language = language,
                .level = level,
            }),
            .chat => try chat.buildPrompt(alloc, .{
                .dialog = q.dialog,
                .medium = ai.Medium.parse(q.medium),
                .language = language,
                .previous = q.previous,
                .next = q.next,
                .translation = q.translation,
                .history = q.history,
                .question = q.question,
                .level = level,
            }),
        };
        defer prompt.deinit(alloc);
        const key = ai_cache.key(provider, model, prompt);

        var arena: std.heap.ArenaAllocator = .init(alloc);
        defer arena.deinit();
        const a = arena.allocator();

        var s: std.json.Stringify = .{ .writer = w };
        try s.beginObject();
        try s.objectField("key");
        try s.write(&key);
        if (q.mode == .translate) {
            const chat_key = ai_cache.chatKey(provider, model, prompt);
            try s.objectField("chat_key");
            try s.write(&chat_key);
            try s.objectField("chat");
            try s.write(try self.transcript(a, chat_key));
        }

        if (q.use_cache and q.mode != .chat) {
            if (try self.cached(a, key)) |answer| switch (q.mode) {
                .translate => {
                    try s.objectField("cached");
                    try s.write(true);
                    try s.objectField("answer");
                    try s.write(answer);
                    try s.endObject();
                    return;
                },
                .quiz => if (quiz.parse(alloc, answer)) |parsed| {
                    var qz = parsed;
                    defer qz.deinit();
                    try s.objectField("cached");
                    try s.write(true);
                    try self.writeQuiz(&s, &qz);
                    try s.endObject();
                    return;
                } else |_| {},
                .define => if (define.parse(alloc, answer)) |parsed| {
                    var d = parsed;
                    defer d.deinit();
                    try s.objectField("cached");
                    try s.write(true);
                    try s.objectField("definition");
                    try s.write(.{ .reading = d.reading, .meaning = d.meaning, .form = d.form, .grammar = d.grammar });
                    try s.endObject();
                    return;
                } else |_| {},
                .chat => unreachable,
            };
        }

        const body = try ai.buildBody(alloc, provider, model, prompt);
        defer alloc.free(body);
        var bearer_buf: [1024]u8 = undefined;
        defer std.crypto.secureZero(u8, &bearer_buf);
        var header_buf: [3]ai.Header = undefined;
        const headers = try ai.requestHeaders(provider, model, q.api_key, &bearer_buf, &header_buf);

        try s.objectField("cached");
        try s.write(false);
        try s.objectField("url");
        try s.write(endpoint);
        try s.objectField("headers");
        try s.write(headers);
        try s.objectField("body");
        try s.write(body);
        try s.endObject();
    }

    /// `{failure}` with the HTTP status or the provider's own message, or
    /// by mode: `{answer}` (`translate`, also cached), `{quiz: {choices,
    /// points}}` (`quiz`), `{answer, points: [{item, category, note}]}`
    /// (`chat`, the turn appended to the cached conversation and its
    /// points logged), `{definition: {reading, meaning, form, grammar}}`
    /// (`define`).
    pub fn writeFinish(self: *Assistant, alloc: std.mem.Allocator, r: Reply, w: *std.Io.Writer) !void {
        const provider = ai.Provider.parse(r.provider) orelse return error.UnknownProvider;
        const answer = try ai.parseAnswer(alloc, provider, r.status, r.body);
        defer answer.deinit(alloc);
        const meta: ai_cache.Meta = .{
            .title = r.title,
            .page = r.page,
            .block = r.block orelse 0,
            .highlight = r.highlight,
            .provider = provider,
            .model = if (r.model.len > 0) r.model else provider.defaultModel(),
        };

        var s: std.json.Stringify = .{ .writer = w };
        const text = switch (answer) {
            .failure => |f| return s.write(.{ .failure = f }),
            .text => |t| t,
        };
        switch (r.mode) {
            .translate => {
                const plain = try ai.plainText(alloc, text);
                defer alloc.free(plain);
                if (parseKey(r.key)) |k| self.store(k, plain, meta);
                try s.write(.{ .answer = plain });
            },
            .quiz => {
                var qz = quiz.parse(alloc, text) catch |err| {
                    const msg = try std.fmt.allocPrint(alloc, "Couldn't read the quiz ({s}). The model said:\n\n{s}", .{ @errorName(err), text[0..@min(text.len, 600)] });
                    defer alloc.free(msg);
                    return s.write(.{ .failure = msg });
                };
                defer qz.deinit();
                if (parseKey(r.key)) |k| self.store(k, text, meta);
                try s.beginObject();
                try self.writeQuiz(&s, &qz);
                try s.endObject();
            },
            .define => {
                var d = define.parse(alloc, text) catch {
                    const msg = try std.fmt.allocPrint(alloc, "Couldn't read the definition. The model said:\n\n{s}", .{text[0..@min(text.len, 600)]});
                    defer alloc.free(msg);
                    return s.write(.{ .failure = msg });
                };
                defer d.deinit();
                if (parseKey(r.key)) |k| self.store(k, text, meta);
                try s.write(.{ .definition = .{ .reading = d.reading, .meaning = d.meaning, .form = d.form, .grammar = d.grammar } });
            },
            .chat => {
                var reply = try chat.parse(alloc, text);
                defer reply.deinit();
                const plain = try ai.plainText(alloc, reply.answer);
                defer alloc.free(plain);
                if (parseKey(r.chat_key)) |k| {
                    self.appendTurn(alloc, k, .{ .question = r.question, .answer = plain, .points = reply.points }, meta) catch |err|
                        std.log.warn("AI cache: chat: {s}", .{@errorName(err)});
                }
                if (self.learner) |l| for (reply.points) |p| {
                    var ev = chat.explainEvent(p);
                    ev.book = if (r.title.len > 0) r.title else null;
                    ev.page = if (r.page > 0) @intCast(r.page) else null;
                    ev.block = r.block;
                    ev.text = if (r.text.len > 0) r.text else null;
                    l.record(ev) catch |err| std.log.warn("learner log: {s}", .{@errorName(err)});
                };
                try s.write(.{ .answer = plain, .points = reply.points });
            },
        }
    }

    /// `quiz` and the choices shuffled, as `"quiz": {choices, points}`.
    fn writeQuiz(self: *Assistant, s: *std.json.Stringify, qz: *quiz.Quiz) !void {
        var seed: [8]u8 = undefined;
        self.io.random(&seed);
        qz.shuffle(std.mem.readInt(u64, &seed, .little));
        try s.objectField("quiz");
        try s.write(.{ .choices = qz.choices, .points = qz.points });
    }

    fn parseKey(text: []const u8) ?ai_cache.Key {
        if (text.len != @sizeOf(ai_cache.Key)) return null;
        return text[0..@sizeOf(ai_cache.Key)].*;
    }

    fn cached(self: *Assistant, alloc: std.mem.Allocator, key: ai_cache.Key) !?[]u8 {
        self.mutex.lockUncancelable(self.io);
        defer self.mutex.unlock(self.io);
        const cache = &(self.cache orelse return null);
        return cache.get(alloc, key);
    }

    /// The turns cached under `chat_key`, or none. In `arena`.
    fn transcript(self: *Assistant, arena: std.mem.Allocator, chat_key: ai_cache.Key) ![]const chat.Turn {
        const text = (try self.cached(arena, chat_key)) orelse return &.{};
        const t = chat.parseTranscript(arena, text) catch return &.{};
        return t.turns;
    }

    /// `turn` added to the conversation cached under `chat_key`. Under the
    /// lock throughout, so two replies landing together both stay.
    fn appendTurn(self: *Assistant, alloc: std.mem.Allocator, chat_key: ai_cache.Key, turn: chat.Turn, meta: ai_cache.Meta) !void {
        self.mutex.lockUncancelable(self.io);
        defer self.mutex.unlock(self.io);
        const cache = &(self.cache orelse return);
        var arena: std.heap.ArenaAllocator = .init(alloc);
        defer arena.deinit();
        const a = arena.allocator();
        var turns: std.ArrayList(chat.Turn) = .empty;
        if (try cache.get(a, chat_key)) |text| {
            if (chat.parseTranscript(a, text)) |t| try turns.appendSlice(a, t.turns) else |_| {}
        }
        try turns.append(a, turn);
        const encoded = try chat.encodeTranscript(a, turns.items);
        try cache.put(chat_key, encoded, meta);
    }

    /// Best effort: an answer that can't be cached is still shown.
    fn store(self: *Assistant, key: ai_cache.Key, answer: []const u8, meta: ai_cache.Meta) void {
        self.mutex.lockUncancelable(self.io);
        defer self.mutex.unlock(self.io);
        const cache = &(self.cache orelse return);
        cache.put(key, answer, meta) catch |err| std.log.warn("AI cache: {s}", .{@errorName(err)});
    }
};
