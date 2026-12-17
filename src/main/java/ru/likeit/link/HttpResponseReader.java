package ru.likeit.link;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.zip.GZIPInputStream;

/** Разбор одного HTTP/1.1-ответа с ограничением размера тела. */
final class HttpResponseReader {

    static final int MAX_HEADER_BYTES = 64 * 1024;

    private HttpResponseReader() {
    }

    static SafeHttp.Response read(InputStream raw, int maxBodyBytes) throws IOException {
        String head = readHead(raw);
        String[] lines = head.split("\r\n", -1);
        if (lines.length == 0 || lines[0].isBlank()) throw new IOException("Пустой ответ");
        int status = statusCode(lines[0]);
        String location = null;
        String contentType = null;
        String encoding = null;
        Integer contentLength = null;
        boolean chunked = false;
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon <= 0) continue;
            String name = lines[i].substring(0, colon).trim();
            String value = lines[i].substring(colon + 1).trim();
            if (name.equalsIgnoreCase("Location")) location = value;
            else if (name.equalsIgnoreCase("Content-Type")) contentType = value;
            else if (name.equalsIgnoreCase("Content-Encoding")) encoding = value;
            else if (name.equalsIgnoreCase("Transfer-Encoding") && value.toLowerCase(Locale.ROOT).contains("chunked")) {
                chunked = true;
            } else if (name.equalsIgnoreCase("Content-Length")) {
                contentLength = parseLength(value);
            }
        }
        Body body = readBody(raw, maxBodyBytes, chunked, contentLength, encoding);
        return new SafeHttp.Response(status, location, contentType, body.bytes(), body.truncated());
    }

    private static Body readBody(InputStream raw, int maxBodyBytes, boolean chunked,
                                 Integer contentLength, String encoding) throws IOException {
        String enc = encoding == null ? "" : encoding.trim().toLowerCase(Locale.ROOT);
        boolean gzip = enc.equals("gzip") || enc.equals("x-gzip");
        boolean identity = enc.isEmpty() || enc.equals("identity");
        if (!gzip && !identity) throw new IOException("Сжатие ответа не поддерживается");

        ChunkedInputStream chunkedBody = null;
        InputStream payload = raw;
        if (chunked) {
            chunkedBody = new ChunkedInputStream(raw, maxBodyBytes);
            payload = chunkedBody;
        } else if (contentLength != null) {
            payload = new BoundedInputStream(raw, contentLength);
        }

        if (gzip) payload = new GZIPInputStream(payload);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int left = maxBodyBytes;
        while (left > 0) {
            int n = payload.read(buf, 0, Math.min(buf.length, left));
            if (n < 0) break;
            out.write(buf, 0, n);
            left -= n;
        }
        boolean truncated = left == 0 && payload.read() >= 0;
        if (chunkedBody != null && chunkedBody.truncated()) truncated = true;
        return new Body(out.toByteArray(), truncated);
    }

    private static String readHead(InputStream raw) throws IOException {
        ByteArrayOutputStream header = new ByteArrayOutputStream();
        int matched = 0;
        while (matched < 4) {
            int b = raw.read();
            if (b < 0) throw new IOException("Неполный ответ");
            header.write(b);
            if (header.size() > MAX_HEADER_BYTES) throw new IOException("Слишком большие заголовки ответа");
            byte expected = matched == 0 || matched == 2 ? (byte) '\r' : (byte) '\n';
            matched = b == (expected & 0xff) ? matched + 1 : (b == '\r' ? 1 : 0);
        }
        String text = header.toString(StandardCharsets.ISO_8859_1);
        int split = text.lastIndexOf("\r\n\r\n");
        if (split < 0) throw new IOException("Неполный ответ");
        return text.substring(0, split);
    }

    private static int statusCode(String line) throws IOException {
        String[] parts = line.split(" ", 3);
        if (parts.length < 2) throw new IOException("Некорректный статус");
        try {
            return Integer.parseInt(parts[1]);
        } catch (NumberFormatException e) {
            throw new IOException("Некорректный статус");
        }
    }

    private static Integer parseLength(String value) throws IOException {
        try {
            int length = Integer.parseInt(value.trim());
            if (length < 0) throw new IOException("Некорректная длина ответа");
            return length;
        } catch (NumberFormatException e) {
            throw new IOException("Некорректная длина ответа");
        }
    }

    private record Body(byte[] bytes, boolean truncated) {
    }

    private static final class BoundedInputStream extends InputStream {
        private final InputStream in;
        private int left;

        private BoundedInputStream(InputStream in, int length) {
            this.in = in;
            this.left = length;
        }

        @Override
        public int read() throws IOException {
            if (left <= 0) return -1;
            int b = in.read();
            if (b >= 0) left--;
            return b;
        }

        @Override
        public int read(byte[] buf, int off, int len) throws IOException {
            if (left <= 0) return -1;
            int n = in.read(buf, off, Math.min(len, left));
            if (n > 0) left -= n;
            return n;
        }
    }

    private static final class ChunkedInputStream extends InputStream {
        private final InputStream in;
        private int compressedLeft;
        private int chunkLeft = 0;
        private boolean done = false;
        private boolean budgetHit = false;
        private boolean stopAfterThis = false;

        private ChunkedInputStream(InputStream in, int maxCompressed) {
            this.in = in;
            this.compressedLeft = maxCompressed;
        }

        boolean truncated() {
            return budgetHit;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : (one[0] & 0xff);
        }

        @Override
        public int read(byte[] buf, int off, int len) throws IOException {
            if (done || len == 0) return done ? -1 : 0;
            if (chunkLeft == 0) {
                int size = nextChunk();
                if (size == 0) {
                    done = true;
                    return -1;
                }
                chunkLeft = size;
            }
            int n = in.read(buf, off, Math.min(len, chunkLeft));
            if (n < 0) throw new EOFException("Обрезанный ответ");
            chunkLeft -= n;
            compressedLeft -= n;
            if (chunkLeft == 0 && !stopAfterThis) readCrlf();
            return n;
        }

        private int nextChunk() throws IOException {
            if (stopAfterThis) {
                done = true;
                return 0;
            }
            String line = readLine();
            int semi = line.indexOf(';');
            String hex = (semi >= 0 ? line.substring(0, semi) : line).trim();
            int size;
            try {
                size = Integer.parseInt(hex, 16);
            } catch (NumberFormatException e) {
                throw new IOException("Некорректный размер блока");
            }
            if (size < 0) throw new IOException("Некорректный размер блока");
            if (size > compressedLeft) {
                budgetHit = true;
                stopAfterThis = true;
                return compressedLeft;
            }
            return size;
        }

        private String readLine() throws IOException {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            int prev = -1;
            while (true) {
                int b = in.read();
                if (b < 0) throw new EOFException("Обрезанный ответ");
                if (prev == '\r' && b == '\n') break;
                if (prev >= 0) line.write(prev);
                prev = b;
                if (line.size() > 8192) throw new IOException("Слишком длинная строка блока");
            }
            return line.toString(StandardCharsets.US_ASCII);
        }

        private void readCrlf() throws IOException {
            int cr = in.read();
            int lf = in.read();
            if (cr != '\r' || lf != '\n') throw new IOException("Обрезанный ответ");
        }
    }
}
