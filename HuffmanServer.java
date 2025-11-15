import com.sun.net.httpserver.*;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.util.*;

/**
 * HuffmanServer.java
 *
 * Single-file server:
 *  - POST /compress (multipart/form-data with field "file") -> JSON result + writes output.huff and decompressed.pgm
 *  - GET  /download/output.huff -> download compressed file
 *  - GET  /download/decompressed.pgm -> download decompressed PGM
 *  - Serves index.html, style.css, script.js if present
 *
 * Compile & Run:
 *   javac HuffmanServer.java
 *   java HuffmanServer
 */
public class HuffmanServer {

    // -------------------- Utilities --------------------
    static void addCORSHeaders(Headers h) {
        h.add("Access-Control-Allow-Origin", "*");
        h.add("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        h.add("Access-Control-Allow-Headers", "Content-Type");
    }

    // -------------------- PGM Reader (P2 + P5) --------------------
    static class PGMImage {
        int width, height, maxVal;
        byte[] pixels;
    }

    // TokenReader to parse header while preserving binary remainder
    static class TokenReader {
        final byte[] data;
        int pos = 0;
        TokenReader(byte[] data) { this.data = data; }

        void skipWhitespaceAndComments() {
            while (pos < data.length) {
                byte b = data[pos];
                if (b == '#') {
                    // skip until newline
                    while (pos < data.length && data[pos] != '\n') pos++;
                    continue;
                }
                if (b == ' ' || b == '\n' || b == '\r' || b == '\t' || b == '\f') {
                    pos++;
                    continue;
                }
                break;
            }
        }

        String nextToken() {
            skipWhitespaceAndComments();
            if (pos >= data.length) return null;
            int start = pos;
            while (pos < data.length) {
                byte b = data[pos];
                if (b == ' ' || b == '\n' || b == '\r' || b == '\t' || b == '\f' || b == '#') break;
                pos++;
            }
            return new String(data, start, pos - start, java.nio.charset.StandardCharsets.US_ASCII);
        }

        int index() { return pos; }
    }

    static PGMImage readPGMFromBytes(byte[] bytes) throws IOException {
        TokenReader tr = new TokenReader(bytes);
        String magic = tr.nextToken();
        if (magic == null) throw new IOException("Empty file");
        if (!magic.equals("P2") && !magic.equals("P5")) throw new IOException("Unsupported PGM magic: " + magic);
        String wtok = tr.nextToken();
        if (wtok == null) throw new IOException("Missing width");
        String htok = tr.nextToken();
        if (htok == null) throw new IOException("Missing height");
        String mxtok = tr.nextToken();
        if (mxtok == null) throw new IOException("Missing maxval");
        int width = Integer.parseInt(wtok);
        int height = Integer.parseInt(htok);
        int maxVal = Integer.parseInt(mxtok);
        if (maxVal > 255) throw new IOException("Only 8-bit PGM supported");

        PGMImage img = new PGMImage();
        img.width = width; img.height = height; img.maxVal = maxVal;
        int total = width * height;
        if (magic.equals("P2")) {
            img.pixels = new byte[total];
            for (int i = 0; i < total; ++i) {
                String tok = tr.nextToken();
                if (tok == null) throw new IOException("PGM truncated (P2): expected " + total + " pixels");
                int v = Integer.parseInt(tok);
                img.pixels[i] = (byte) v;
            }
        } else {
            // P5: binary data begins at current index, but there may be a single whitespace
            int dataStart = tr.index();
            // if there's a single newline or whitespace char, skip it
            if (dataStart < bytes.length && (bytes[dataStart] == '\n' || bytes[dataStart] == '\r' || bytes[dataStart] == ' ' || bytes[dataStart] == '\t')) {
                dataStart++;
            }
            int remaining = bytes.length - dataStart;
            if (remaining < total) throw new IOException("PGM truncated (P5): expected " + total + " bytes, found " + remaining);
            img.pixels = Arrays.copyOfRange(bytes, dataStart, dataStart + total);
        }
        return img;
    }

    static byte[] makePGMBytes(PGMImage img) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        String header = "P5\n" + img.width + " " + img.height + "\n" + img.maxVal + "\n";
        baos.write(header.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        baos.write(img.pixels);
        return baos.toByteArray();
    }

    // -------------------- Huffman (build tree + codes) --------------------
    static class Node {
        int pixel; // 0..255 for leaf, -1 for internal
        int freq;
        Node left, right;
        Node(int p, int f) { pixel = p; freq = f; }
        boolean isLeaf() { return left == null && right == null; }
    }

    static Node buildHuffmanTree(Map<Integer,Integer> freq) {
        PriorityQueue<Node> pq = new PriorityQueue<>(Comparator.comparingInt(n -> n.freq));
        for (Map.Entry<Integer,Integer> e : freq.entrySet()) pq.add(new Node(e.getKey(), e.getValue()));
        if (pq.isEmpty()) return null;
        if (pq.size() == 1) {
            // ensure tree has two nodes
            Node single = pq.poll();
            Node dummy = new Node((single.pixel == 0 ? 1 : 0), 0);
            Node parent = new Node(-1, single.freq + dummy.freq);
            parent.left = single;
            parent.right = dummy;
            return parent;
        }
        while (pq.size() > 1) {
            Node a = pq.poll();
            Node b = pq.poll();
            Node p = new Node(-1, a.freq + b.freq);
            p.left = a; p.right = b;
            pq.add(p);
        }
        return pq.poll();
    }

    static void generateCodes(Node node, String prefix, String[] table) {
        if (node == null) return;
        if (node.isLeaf()) {
            table[node.pixel] = (prefix.length() == 0) ? "0" : prefix;
            return;
        }
        generateCodes(node.left, prefix + "0", table);
        generateCodes(node.right, prefix + "1", table);
    }

    // -------------------- Compressed file format helpers --------------------
    // format: int bitsCount, int width, int height, then packed bytes (bitsCount bits, padded right)
    static void writeCompressedFile(File outFile, String bitString, int width, int height) throws IOException {
        try (DataOutputStream dos = new DataOutputStream(new FileOutputStream(outFile))) {
            int bitsCount = bitString.length();
            dos.writeInt(bitsCount);
            dos.writeInt(width);
            dos.writeInt(height);
            for (int i = 0; i < bitsCount; i += 8) {
                String chunk = bitString.substring(i, Math.min(i+8, bitsCount));
                if (chunk.length() < 8) chunk = String.format("%-8s", chunk).replace(' ', '0');
                int val = Integer.parseInt(chunk, 2);
                dos.writeByte(val);
            }
        }
    }

    static class CompressedData {
        String bits;
        int width, height;
    }

    static CompressedData readCompressedFile(File inFile) throws IOException {
        try (DataInputStream dis = new DataInputStream(new FileInputStream(inFile))) {
            int bitsCount = dis.readInt();
            int width = dis.readInt();
            int height = dis.readInt();
            int bytesNeeded = (bitsCount + 7) / 8;
            byte[] buf = new byte[bytesNeeded];
            int got = dis.read(buf);
            if (got < bytesNeeded) {
                int pos = (got < 0 ? 0 : got);
                while (pos < bytesNeeded) {
                    int r = dis.read(buf, pos, bytesNeeded - pos);
                    if (r < 0) break;
                    pos += r;
                }
            }
            StringBuilder sb = new StringBuilder(bitsCount);
            int produced = 0;
            for (int i = 0; i < bytesNeeded; ++i) {
                int v = buf[i] & 0xFF;
                String s = Integer.toBinaryString(v);
                String eight = String.format("%8s", s).replace(' ', '0');
                if (produced + 8 <= bitsCount) sb.append(eight);
                else {
                    int rem = bitsCount - produced;
                    sb.append(eight.substring(0, rem));
                }
                produced += 8;
            }
            CompressedData cd = new CompressedData();
            cd.bits = sb.toString();
            cd.width = width; cd.height = height;
            return cd;
        }
    }

    static byte[] decompressBits(String bits, Node root) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        Node cur = root;
        for (int i = 0; i < bits.length(); ++i) {
            char c = bits.charAt(i);
            cur = (c == '0') ? cur.left : cur.right;
            if (cur == null) throw new IOException("Invalid bitstream");
            if (cur.isLeaf()) {
                baos.write((byte)cur.pixel);
                cur = root;
            }
        }
        return baos.toByteArray();
    }

    // -------------------- Multipart parser --------------------
    static class Part { String name; String filename; byte[] data; }

    static int indexOf(byte[] data, byte[] pattern, int start) {
        outer:
        for (int i = Math.max(0, start); i <= data.length - pattern.length; ++i) {
            for (int j = 0; j < pattern.length; ++j) {
                if (data[i+j] != pattern[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    static List<Part> parseMultipart(byte[] body, String contentType) throws IOException {
        List<Part> parts = new ArrayList<>();
        String boundary = null;
        String[] ctParts = contentType.split(";");
        for (String p : ctParts) {
            p = p.trim();
            if (p.startsWith("boundary=")) {
                boundary = p.substring("boundary=".length());
                if (boundary.startsWith("\"") && boundary.endsWith("\"")) boundary = boundary.substring(1, boundary.length()-1);
                break;
            }
        }
        if (boundary == null) throw new IOException("No boundary in Content-Type");
        byte[] boundaryBytes = ("--" + boundary).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] boundaryEndBytes = ("--" + boundary + "--").getBytes(java.nio.charset.StandardCharsets.US_ASCII);

        int pos = indexOf(body, boundaryBytes, 0);
        if (pos < 0) throw new IOException("Bad multipart: no boundary start");
        pos += boundaryBytes.length;

        while (true) {
            // skip CRLF
            if (pos + 2 <= body.length && body[pos] == '\r' && body[pos+1] == '\n') pos += 2;

            int headerEnd = indexOf(body, "\r\n\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII), pos);
            if (headerEnd < 0) break;
            String headers = new String(body, pos, headerEnd - pos, java.nio.charset.StandardCharsets.US_ASCII);
            pos = headerEnd + 4;

            String name = null, filename = null;
            for (String line : headers.split("\r\n")) {
                String lower = line.toLowerCase();
                if (lower.startsWith("content-disposition:")) {
                    int idxName = line.indexOf("name=");
                    if (idxName >= 0) {
                        int s = line.indexOf('"', idxName);
                        int e = line.indexOf('"', s+1);
                        if (s >=0 && e > s) name = line.substring(s+1, e);
                    }
                    int idxFile = line.indexOf("filename=");
                    if (idxFile >= 0) {
                        int s = line.indexOf('"', idxFile);
                        int e = line.indexOf('"', s+1);
                        if (s >=0 && e > s) filename = line.substring(s+1, e);
                    }
                }
            }

            int nextBoundary = indexOf(body, boundaryBytes, pos);
            int nextEndBoundary = indexOf(body, boundaryEndBytes, pos);
            int partEnd;
            if (nextBoundary < 0 && nextEndBoundary < 0) partEnd = body.length;
            else if (nextBoundary < 0) partEnd = nextEndBoundary;
            else if (nextEndBoundary < 0) partEnd = nextBoundary;
            else partEnd = Math.min(nextBoundary, nextEndBoundary);

            int dataEnd = partEnd;
            if (dataEnd - 2 >= pos && body[dataEnd - 2] == '\r' && body[dataEnd - 1] == '\n') dataEnd -= 2;

            byte[] partData = Arrays.copyOfRange(body, pos, dataEnd);

            Part p = new Part(); p.name = name; p.filename = filename; p.data = partData;
            parts.add(p);

            pos = partEnd + boundaryBytes.length;
            if (partEnd == nextEndBoundary) break;
        }
        return parts;
    }

    // -------------------- Process PGM -> compress -> decompress --------------------
    static Map<String,Object> processPGM(byte[] uploadedBytes) throws Exception {
        Map<String,Object> result = new HashMap<>();

        // Parse PGM from bytes
        PGMImage img = readPGMFromBytes(uploadedBytes);
        int width = img.width, height = img.height;
        byte[] pixels = img.pixels;

        // frequency
        Map<Integer,Integer> freq = new HashMap<>();
        for (byte b : pixels) {
            int v = b & 0xFF;
            freq.put(v, freq.getOrDefault(v, 0) + 1);
        }

        // build tree and codes
        Node root = buildHuffmanTree(freq);
        if (root == null) throw new Exception("Empty image");
        String[] codes = new String[256];
        generateCodes(root, "", codes);

        // encode to bitstring
        StringBuilder bitBuilder = new StringBuilder();
        for (byte b : pixels) {
            String c = codes[b & 0xFF];
            if (c == null) throw new Exception("Missing code for pixel");
            bitBuilder.append(c);
        }
        String bitString = bitBuilder.toString();

        // write compressed file
        File compressedFile = new File("output.huff");
        writeCompressedFile(compressedFile, bitString, width, height);

        // read back compressed and decompress using same tree
        CompressedData cd = readCompressedFile(compressedFile);
        byte[] decompressed = decompressBits(cd.bits, root);

        // write decompressed PGM
        PGMImage outImg = new PGMImage();
        outImg.width = cd.width; outImg.height = cd.height; outImg.maxVal = img.maxVal; outImg.pixels = decompressed;
        byte[] pgmBytes = makePGMBytes(outImg);
        Files.write(Paths.get("decompressed.pgm"), pgmBytes);

        long originalSize = uploadedBytes.length;
        long compressedSize = compressedFile.length();
        double ratio = ((double) compressedSize) / Math.max(1.0, originalSize);

        result.put("originalSize", originalSize);
        result.put("compressedSize", compressedSize);
        result.put("ratio", ratio);
        result.put("downloadCompressed", "/download/output.huff");
        result.put("downloadDecompressed", "/download/decompressed.pgm");
        return result;
    }

    // -------------------- Serve static files helper --------------------
    static void serveFile(HttpExchange exchange, Path file) throws IOException {
        if (!Files.exists(file)) {
            byte[] notFound = "404 Not Found".getBytes();
            exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
            addCORSHeaders(exchange.getResponseHeaders());
            exchange.sendResponseHeaders(404, notFound.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(notFound); }
            return;
        }
        String ct = Files.probeContentType(file);
        if (ct == null) ct = "application/octet-stream";
        exchange.getResponseHeaders().set("Content-Type", ct);
        addCORSHeaders(exchange.getResponseHeaders());
        byte[] bytes = Files.readAllBytes(file);
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) { os.write(bytes); }
    }

    // -------------------- Main: setup server --------------------
    public static void main(String[] args) throws Exception {
        int port = 8000;
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);

        System.out.println("HuffmanServer running at http://localhost:" + port);

        // Serve index.html if exists
        server.createContext("/", exchange -> {
            addCORSHeaders(exchange.getResponseHeaders());
            String method = exchange.getRequestMethod();
            if ("OPTIONS".equalsIgnoreCase(method)) {
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            Path index = Paths.get("index.html");
            if (Files.exists(index)) {
                serveFile(exchange, index);
            } else {
                String html = "<html><body><h3>Place index.html in this folder and refresh.</h3></body></html>";
                byte[] out = html.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
                addCORSHeaders(exchange.getResponseHeaders());
                exchange.sendResponseHeaders(200, out.length);
                try (OutputStream os = exchange.getResponseBody()) { os.write(out); }
            }
        });

        // static assets
        server.createContext("/style.css", exchange -> {
            addCORSHeaders(exchange.getResponseHeaders());
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) { exchange.sendResponseHeaders(405, -1); return; }
            serveFile(exchange, Paths.get("style.css"));
        });
        server.createContext("/script.js", exchange -> {
            addCORSHeaders(exchange.getResponseHeaders());
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) { exchange.sendResponseHeaders(405, -1); return; }
            serveFile(exchange, Paths.get("script.js"));
        });

        // download endpoints
        server.createContext("/download/output.huff", exchange -> {
            addCORSHeaders(exchange.getResponseHeaders());
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) { exchange.sendResponseHeaders(405, -1); return; }
            Path p = Paths.get("output.huff");
            if (!Files.exists(p)) { exchange.sendResponseHeaders(404, -1); return; }
            exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"output.huff\"");
            serveFile(exchange, p);
        });

        server.createContext("/download/decompressed.pgm", exchange -> {
            addCORSHeaders(exchange.getResponseHeaders());
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) { exchange.sendResponseHeaders(405, -1); return; }
            Path p = Paths.get("decompressed.pgm");
            if (!Files.exists(p)) { exchange.sendResponseHeaders(404, -1); return; }
            exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"decompressed.pgm\"");
            serveFile(exchange, p);
        });

        // compress endpoint (multipart)
        server.createContext("/compress", exchange -> {
            addCORSHeaders(exchange.getResponseHeaders());
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            Headers reqHeaders = exchange.getRequestHeaders();
            String contentType = reqHeaders.getFirst("Content-Type");
            if (contentType == null || !contentType.startsWith("multipart/form-data")) {
                // also accept raw binary PGM (application/octet-stream)
                try {
                    byte[] raw = exchange.getRequestBody().readAllBytes();
                    Map<String,Object> res = processPGM(raw);
                    String json = String.format(Locale.US,
                            "{\"original\":%d,\"compressed\":%d,\"ratio\":%.6f,\"downloadCompressed\":\"%s\",\"downloadDecompressed\":\"%s\"}",
                            (long)res.get("originalSize"),
                            (long)res.get("compressedSize"),
                            (double)res.get("ratio"),
                            res.get("downloadCompressed"),
                            res.get("downloadDecompressed")
                    );
                    byte[] out = json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                    addCORSHeaders(exchange.getResponseHeaders());
                    exchange.sendResponseHeaders(200, out.length);
                    try (OutputStream os = exchange.getResponseBody()) { os.write(out); }
                    return;
                } catch (Exception ex) {
                    String err = "Expected multipart/form-data or raw PGM body.";
                    byte[] out = err.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(400, out.length);
                    try (OutputStream os = exchange.getResponseBody()) { os.write(out); }
                    return;
                }
            }

            try {
                // read entire body
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                try (InputStream is = exchange.getRequestBody()) {
                    byte[] buf = new byte[8192];
                    int r;
                    while ((r = is.read(buf)) != -1) baos.write(buf, 0, r);
                }
                byte[] body = baos.toByteArray();
                List<Part> parts = parseMultipart(body, contentType);
                Part filePart = null;
                for (Part p : parts) if ("file".equals(p.name)) { filePart = p; break; }
                if (filePart == null) {
                    String err = "No file part named 'file' in multipart";
                    byte[] out = err.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(400, out.length);
                    try (OutputStream os = exchange.getResponseBody()) { os.write(out); }
                    return;
                }

                Map<String,Object> res = processPGM(filePart.data);
                String json = String.format(Locale.US,
                        "{\"original\":%d,\"compressed\":%d,\"ratio\":%.6f,\"downloadCompressed\":\"%s\",\"downloadDecompressed\":\"%s\"}",
                        (long)res.get("originalSize"),
                        (long)res.get("compressedSize"),
                        (double)res.get("ratio"),
                        res.get("downloadCompressed"),
                        res.get("downloadDecompressed")
                );
                byte[] out = json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                addCORSHeaders(exchange.getResponseHeaders());
                exchange.sendResponseHeaders(200, out.length);
                try (OutputStream os = exchange.getResponseBody()) { os.write(out); }
            } catch (Exception e) {
                e.printStackTrace();
                String err = "Processing failed: " + e.getMessage();
                byte[] out = err.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(500, out.length);
                try (OutputStream os = exchange.getResponseBody()) { os.write(out); }
            }
        });

        server.setExecutor(null);
        server.start();
    }
}
