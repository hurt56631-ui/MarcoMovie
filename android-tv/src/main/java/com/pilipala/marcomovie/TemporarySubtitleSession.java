package com.pilipala.marcomovie;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.regex.Pattern;

/** Session-scoped, private subtitle storage. Call disk operations on an I/O worker. */
final class TemporarySubtitleSession implements AutoCloseable {
    static final int MAX_BYTES = 2 * 1024 * 1024;
    static final int MAX_FILES = 8;
    private static final String PREFIX = "subtitle-session-";
    private static final Pattern SRT = Pattern.compile(
            "(?m)^[ \\t]*\\d{2,}:\\d{2}:\\d{2}[,.]\\d{3}[ \\t]+-->[ \\t]+"
                    + "\\d{2,}:\\d{2}:\\d{2}[,.]\\d{3}[^\\n]*\\n[ \\t]*[^\\s]");
    private static final Pattern VTT = Pattern.compile(
            "(?m)^[ \\t]*(?:\\d{2,}:)?\\d{2}:\\d{2}\\.\\d{3}[ \\t]+-->[ \\t]+"
                    + "(?:\\d{2,}:)?\\d{2}:\\d{2}\\.\\d{3}[^\\n]*\\n[ \\t]*[^\\s]");
    private static final Pattern ASS = Pattern.compile("(?mi)^[ \\t]*Dialogue[ \\t]*:");
    private static final Pattern EVENTS = Pattern.compile("(?mi)^[ \\t]*\\[Events\\][ \\t]*$");
    private final File directory;
    private final String token;
    private boolean closed;
    private int files;

    TemporarySubtitleSession(File privateCacheRoot) throws IOException {
        if (!privateCacheRoot.isDirectory() && !privateCacheRoot.mkdirs()) {
            throw new IOException("Cannot create subtitle cache");
        }
        token = randomHex();
        directory = new File(privateCacheRoot, PREFIX + randomHex());
        if (!directory.mkdir()) throw new IOException("Cannot create subtitle session");
    }

    synchronized String uploadToken() {
        if (closed) throw new IllegalStateException("Session has ended");
        return token;
    }

    synchronized File receive(String suppliedToken, byte[] body) throws IOException {
        if (closed || suppliedToken == null || suppliedToken.length() != 48 || !MessageDigest.isEqual(
                token.getBytes(StandardCharsets.US_ASCII),
                suppliedToken.getBytes(StandardCharsets.UTF_8))) {
            throw new SecurityException("Invalid or expired subtitle session");
        }
        if (body == null || body.length == 0 || body.length > MAX_BYTES) {
            throw new IOException("Subtitle must be between 1 byte and 2 MiB");
        }
        if (files >= MAX_FILES) throw new IOException("Subtitle session limit reached");
        String text = decode(body);
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        text = text.replace("\r\n", "\n").replace('\r', '\n');
        if (text.indexOf('\0') >= 0) throw new IOException("Binary subtitles are not supported");
        String ext = detectFormat(text);
        byte[] normalized = text.getBytes(StandardCharsets.UTF_8);
        if (normalized.length > MAX_BYTES) throw new IOException("Subtitle too large");
        File out = new File(directory, "track-" + randomHex() + ext);
        if (!out.createNewFile()) throw new IOException("Cannot create temporary subtitle");
        try (FileOutputStream stream = new FileOutputStream(out)) {
            stream.write(normalized);
        } catch (IOException e) {
            out.delete();
            throw e;
        }
        files++;
        return out;
    }

    synchronized File receiveText(String suppliedToken, String text) throws IOException {
        if (text == null || text.length() > MAX_BYTES) throw new IOException("Subtitle too large");
        return receive(suppliedToken, text.getBytes(StandardCharsets.UTF_8));
    }

    private static String decode(byte[] data) throws IOException {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(data)).toString();
        } catch (CharacterCodingException error) {
            throw new IOException("Only valid UTF-8 subtitle text is accepted", error);
        }
    }

    private static String detectFormat(String text) throws IOException {
        if (text.startsWith("WEBVTT") && text.length() > 6
                && (text.charAt(6) == '\n' || text.charAt(6) == ' ' || text.charAt(6) == '\t')) {
            if (VTT.matcher(text).find()) return ".vtt";
        } else if (EVENTS.matcher(text).find() && ASS.matcher(text).find()) {
            return ".ass";
        } else if (SRT.matcher(text).find()) {
            return ".srt";
        }
        throw new IOException("Unsupported or empty subtitle: expected SRT, VTT or ASS text");
    }

    private static String randomHex() {
        byte[] bytes = new byte[24];
        new SecureRandom().nextBytes(bytes);
        StringBuilder out = new StringBuilder(48);
        for (byte b : bytes) {
            int v = b & 255;
            out.append(Character.forDigit(v >>> 4, 16));
            out.append(Character.forDigit(v & 15, 16));
        }
        return out.toString();
    }

    synchronized void invalidate() {
        closed = true;
    }

    @Override
    public synchronized void close() throws IOException {
        closed = true;
        deleteSessionDirectory(directory);
    }

    static void cleanAfterCrash(File privateCacheRoot) throws IOException {
        if (!privateCacheRoot.exists()) return;
        File[] children = privateCacheRoot.listFiles();
        if (children == null) throw new IOException("Cannot list subtitle cache");
        for (File child : children) {
            if (child.getName().matches(PREFIX + "[0-9a-f]{48}") && child.isDirectory()) {
                deleteSessionDirectory(child);
            }
        }
    }

    private static void deleteSessionDirectory(File dir) throws IOException {
        if (!dir.exists()) return;
        File[] files = dir.listFiles();
        if (files == null) throw new IOException("Cannot list subtitle session");
        for (File f : files) {
            if (!f.isFile() || !f.getName().matches("track-[0-9a-f]{48}\\.(srt|vtt|ass)")) {
                throw new IOException("Unexpected subtitle cache entry");
            }
            if (!f.delete() && f.exists()) throw new IOException("Cannot remove temporary subtitle");
        }
        if (!dir.delete() && dir.exists()) throw new IOException("Cannot remove subtitle session");
    }
}
