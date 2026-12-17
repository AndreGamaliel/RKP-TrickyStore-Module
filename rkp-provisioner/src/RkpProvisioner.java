/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 * Based on Yasvara Project's RkpProvisioner.kt (Apache-2.0) & Duck-ToolBox V2 flow (MIT).
 *
 * Pure standard-library Java 11 RKP CSR v2 provisioner for Android ART (app_process64).
 * Zero external JAR dependencies: uses java.security, javax.net.ssl, and java.util.Base64.
 *
 * Usage:
 *   app_process64 -Djava.class.path=rkp_provisioner.dex / RkpProvisioner <mode> [rkp_ta_path] [keybox_path]
 *
 * Modes:
 *   force       Always provision a fresh Google RKP keybox and write atomically.
 *   auto        Provision only if keybox is missing, non-RKP/invalid, or expires within 48h.
 *   status      Print human-readable status of current keybox.xml.
 *   status-json Print compact JSON status for KSU WebUI.
 *
 * Exit codes:
 *   0  Success (or still valid in auto mode)
 *   10 KeyMint TA rejected CSR (post-fix TA, e.g. status -100) — stop auto-retry
 *   1  Transient / network / usage error
 */

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.HttpsURLConnection;

public final class RkpProvisioner {
    private static final String SERVER = "https://remoteprovisioning.googleapis.com/v1";
    private static final String FETCH_EEK_URL = SERVER + ":fetchEekChain";
    private static final String SIGN_CERTIFICATES_URL = SERVER + ":signCertificates";
    private static final String DEVICE_ID = "RKP-TrickyStore";
    private static final String USER_AGENT = "Android-RKP/2.0";
    private static final int TIMEOUT_MS = 20_000;
    private static final int MAX_RESPONSE_BYTES = 256 * 1024;
    private static final int MAX_CHALLENGE_LEN = 64;
    private static final long RENEW_WINDOW_MS = 48L * 3600L * 1000L;

    private static final String DEFAULT_RKP_TA = "/data/adb/modules/tricky_store/bin/rkp_ta";
    private static final String DEFAULT_KEYBOX = "/data/adb/tricky_store/keybox.xml";

    private static final class ProvisionException extends Exception {
        final String code;
        final int exitCode;
        ProvisionException(String code, String message, int exitCode) {
            super(message);
            this.code = code;
            this.exitCode = exitCode;
        }
        ProvisionException(String code, String message) {
            this(code, message, 1);
        }
    }

    public static void main(String[] args) {
        String mode = args.length > 0 ? args[0] : "status";
        String rkpTaPath = args.length > 1 ? args[1] : DEFAULT_RKP_TA;
        String keyboxPath = args.length > 2 ? args[2] : DEFAULT_KEYBOX;

        try {
            switch (mode) {
                case "status":
                    printStatus(new File(keyboxPath), false);
                    System.exit(0);
                    break;
                case "status-json":
                    printStatus(new File(keyboxPath), true);
                    System.exit(0);
                    break;
                case "auto":
                    runAuto(rkpTaPath, new File(keyboxPath));
                    System.exit(0);
                    break;
                case "force":
                    runForce(rkpTaPath, new File(keyboxPath));
                    System.exit(0);
                    break;
                default:
                    System.err.println("Unknown mode: " + mode + " (use: force | auto | status | status-json)");
                    System.exit(1);
            }
        } catch (ProvisionException e) {
            System.err.println("ERROR [" + e.code + "]: " + e.getMessage());
            System.exit(e.exitCode);
        } catch (Exception e) {
            System.err.println("ERROR [" + e.getClass().getSimpleName() + "]: " + e.getMessage());
            System.exit(1);
        }
    }

    private static void runAuto(String rkpTaPath, File keyboxFile) throws Exception {
        File manualFlag = new File(keyboxFile.getAbsoluteFile().getParentFile(), ".manual_keybox");
        if (manualFlag.exists()) {
            System.out.println("RKP auto: .manual_keybox flag present, skipping.");
            return;
        }
        KeyboxInfo info = inspectKeybox(keyboxFile);
        if (info.exists && info.certCount > 0 && !info.deviceId.isEmpty()
                && !"sw".equals(info.deviceId) && !DEVICE_ID.equals(info.deviceId)) {
            System.out.println("RKP auto: custom/manual keybox detected (DeviceID=" + info.deviceId + "), skipping.");
            return;
        }
        if (info.exists && info.certCount > 0 && DEVICE_ID.equals(info.deviceId) && info.remainingMs > RENEW_WINDOW_MS) {
            long hours = info.remainingMs / 3600_000L;
            System.out.println("RKP auto: keybox still valid (" + hours + "h remaining), skipping.");
            return;
        }
        runForce(rkpTaPath, keyboxFile);
    }

    private static void runForce(String rkpTaPath, File keyboxFile) throws Exception {
        System.out.println("[1/4] Fetching challenge from Google RKP...");
        String fingerprint = readProp("ro.build.fingerprint");
        if (fingerprint.isEmpty()) {
            throw new ProvisionException("missing_fingerprint", "ro.build.fingerprint is empty");
        }
        byte[] challenge = fetchChallenge(fingerprint);

        System.out.println("[2/4] Generating EC P-256 keypair & exchanging CSR v2 with Qualcomm KeyMint TA...");
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair keyPair = kpg.generateKeyPair();
        ECPublicKey pubKey = (ECPublicKey) keyPair.getPublic();
        byte[] csr = exchangeWithTa(rkpTaPath, challenge, pubKey);

        System.out.println("[3/4] Submitting CSR to Google RKP signCertificates...");
        byte[] chainDer = submitCsr(csr, challenge);
        List<X509Certificate> certs = parseCertificates(chainDer);
        verifyChainContains(certs, pubKey);
        List<X509Certificate> ordered = orderChain(certs);

        System.out.println("[4/4] Writing verified keybox (" + ordered.size() + " certs) to " + keyboxFile.getAbsolutePath() + "...");
        String xml = buildKeyboxXml(keyPair.getPrivate(), ordered);
        writeAtomic(keyboxFile, xml);

        X509Certificate leaf = ordered.get(0);
        System.out.println("SUCCESS! Provisioned Google RKP keybox:");
        System.out.println("  Subject   : " + leaf.getSubjectX500Principal().getName());
        System.out.println("  Issuer    : " + leaf.getIssuerX500Principal().getName());
        System.out.println("  Valid To  : " + formatUtc(leaf.getNotAfter()));
        System.out.println("  Certs     : " + ordered.size());
    }

    private static byte[] fetchChallenge(String fingerprint) throws Exception {
        ByteArrayOutputStream req = new ByteArrayOutputStream();
        cborMapHeader(2, req);
        cborText("fingerprint", req);
        cborText(fingerprint, req);
        cborText("id", req);
        cborUnsigned(42L, req);

        byte[] resp = httpPost(FETCH_EEK_URL, req.toByteArray());
        Object decoded = new CborReader(resp).readValue(0);
        if (!(decoded instanceof List<?>)) {
            throw new ProvisionException("invalid_response", "RKP EEK response is not a CBOR array");
        }
        List<?> items = (List<?>) decoded;
        if (items.size() < 2 || !(items.get(1) instanceof byte[])) {
            throw new ProvisionException("invalid_response", "RKP EEK response missing challenge");
        }
        byte[] challenge = (byte[]) items.get(1);
        if (challenge.length == 0 || challenge.length > MAX_CHALLENGE_LEN) {
            throw new ProvisionException("invalid_response", "Invalid challenge length: " + challenge.length);
        }
        return challenge;
    }

    private static byte[] exchangeWithTa(String rkpTaPath, byte[] challenge, ECPublicKey pub) throws Exception {
        File bin = new File(rkpTaPath);
        if (!bin.isFile()) {
            throw new ProvisionException("missing_rkp_ta", "rkp_ta binary not found at " + rkpTaPath);
        }
        ProcessBuilder pb = new ProcessBuilder(
            rkpTaPath,
            "--challenge", toHex(challenge),
            "--x", toHex(fixed32(pub.getW().getAffineX())),
            "--y", toHex(fixed32(pub.getW().getAffineY()))
        );
        pb.environment().put("LD_LIBRARY_PATH", "/system/lib64:/vendor/lib64");
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(line);
            }
        }
        proc.waitFor();

        String jsonLine = null;
        for (String l : sb.toString().split("\n")) {
            String t = l.trim();
            if (t.startsWith("{") && t.endsWith("}")) {
                jsonLine = t;
            }
        }
        if (jsonLine == null) {
            throw new ProvisionException("ta_transport_error", "rkp_ta produced no JSON: " + sb.toString().trim());
        }
        if (jsonLine.contains("\"ok\":true")) {
            String payloadHex = extractJsonString(jsonLine, "payload_hex");
            if (payloadHex == null || payloadHex.isEmpty()) {
                throw new ProvisionException("invalid_ta_response", "rkp_ta returned empty payload_hex");
            }
            return fromHex(payloadHex);
        }
        String code = extractJsonString(jsonLine, "code");
        String msg = extractJsonString(jsonLine, "message");
        Integer status = extractJsonInt(jsonLine, "status");
        int exitCode = ("ta_rejected".equals(code) || (status != null && status == -100)) ? 10 : 1;
        throw new ProvisionException(
            code != null ? code : "ta_error",
            (msg != null ? msg : "KeyMint TA failed") + (status != null ? " (status=" + status + ")" : ""),
            exitCode
        );
    }

    private static byte[] submitCsr(byte[] csr, byte[] challenge) throws Exception {
        String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(challenge);
        byte[] resp = httpPost(SIGN_CERTIFICATES_URL + "?challenge=" + encoded, csr);
        Object decoded = new CborReader(resp).readValue(0);
        if (!(decoded instanceof List<?>)) {
            throw new ProvisionException("invalid_response", "RKP signCertificates response is not a CBOR array");
        }
        List<?> top = (List<?>) decoded;
        if (top.isEmpty()) {
            throw new ProvisionException("invalid_response", "Empty RKP certificate response");
        }
        List<?> inner = (top.get(0) instanceof List<?>) ? (List<?>) top.get(0) : top;
        if (inner.size() < 2 || !(inner.get(0) instanceof byte[]) || !(inner.get(1) instanceof List<?>)) {
            throw new ProvisionException("invalid_response", "Malformed RKP certificate response structure");
        }
        byte[] shared = (byte[]) inner.get(0);
        List<?> uniqueList = (List<?>) inner.get(1);
        if (uniqueList.isEmpty() || !(uniqueList.get(0) instanceof byte[])) {
            throw new ProvisionException("invalid_response", "RKP response missing unique leaf cert");
        }
        byte[] unique = (byte[]) uniqueList.get(0);
        byte[] combined = new byte[shared.length + unique.length];
        System.arraycopy(shared, 0, combined, 0, shared.length);
        System.arraycopy(unique, 0, combined, shared.length, unique.length);
        return combined;
    }

    private static List<X509Certificate> parseCertificates(byte[] chain) throws Exception {
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        List<X509Certificate> certs = new ArrayList<>();
        int offset = 0;
        while (offset < chain.length) {
            if (chain[offset] != 0x30) {
                throw new ProvisionException("invalid_chain", "Unexpected trailing bytes in DER chain");
            }
            int[] hl = derHeaderAndLength(chain, offset);
            if (hl == null) {
                throw new ProvisionException("invalid_chain", "Invalid DER length in certificate chain");
            }
            int end = offset + hl[0] + hl[1];
            if (end > chain.length) {
                throw new ProvisionException("invalid_chain", "Truncated certificate in DER chain");
            }
            byte[] slice = Arrays.copyOfRange(chain, offset, end);
            certs.add((X509Certificate) cf.generateCertificate(new ByteArrayInputStream(slice)));
            offset = end;
        }
        if (certs.isEmpty()) {
            throw new ProvisionException("invalid_chain", "Certificate chain is empty");
        }
        return certs;
    }

    private static int[] derHeaderAndLength(byte[] b, int off) {
        if (off + 2 > b.length) return null;
        int first = b[off + 1] & 0xff;
        if (first < 0x80) return new int[]{2, first};
        int count = first & 0x7f;
        if (count == 0 || count > 4 || off + 2 + count > b.length) return null;
        int len = 0;
        for (int i = 0; i < count; i++) {
            len = (len << 8) | (b[off + 2 + i] & 0xff);
        }
        return new int[]{2 + count, len};
    }

    private static void verifyChainContains(List<X509Certificate> certs, ECPublicKey expected) throws Exception {
        for (X509Certificate c : certs) {
            if (c.getPublicKey() instanceof ECPublicKey) {
                ECPublicKey k = (ECPublicKey) c.getPublicKey();
                if (k.getW().equals(expected.getW())) {
                    return;
                }
            }
        }
        throw new ProvisionException("key_mismatch", "Issued RKP certificate chain does not match generated keypair");
    }

    private static List<X509Certificate> orderChain(List<X509Certificate> certs) throws Exception {
        X509Certificate leaf = null;
        for (X509Certificate cand : certs) {
            boolean isIssuerOfOther = false;
            for (X509Certificate other : certs) {
                if (!other.getSubjectX500Principal().equals(other.getIssuerX500Principal())
                        && other.getIssuerX500Principal().equals(cand.getSubjectX500Principal())) {
                    isIssuerOfOther = true;
                    break;
                }
            }
            if (!isIssuerOfOther) {
                leaf = cand;
                break;
            }
        }
        if (leaf == null) {
            throw new ProvisionException("invalid_chain", "Could not locate leaf certificate");
        }
        List<X509Certificate> ordered = new ArrayList<>();
        ordered.add(leaf);
        X509Certificate cur = leaf;
        while (!cur.getSubjectX500Principal().equals(cur.getIssuerX500Principal())) {
            X509Certificate next = null;
            for (X509Certificate c : certs) {
                if (c.getSubjectX500Principal().equals(cur.getIssuerX500Principal())) {
                    next = c;
                    break;
                }
            }
            if (next == null) {
                if (ordered.size() == certs.size()) {
                    break;
                }
                throw new ProvisionException("invalid_chain", "Broken issuer chain");
            }
            if (ordered.contains(next)) {
                throw new ProvisionException("invalid_chain", "Cyclic issuer chain");
            }
            ordered.add(next);
            cur = next;
        }
        return ordered;
    }

    private static String buildKeyboxXml(PrivateKey priv, List<X509Certificate> chain) throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\"?>\n");
        sb.append("<AndroidAttestation>\n");
        sb.append("    <NumberOfKeyboxes>1</NumberOfKeyboxes>\n");
        sb.append("    <Keybox DeviceID=\"").append(DEVICE_ID).append("\">\n");
        sb.append("        <Key algorithm=\"ecdsa\">\n");
        sb.append("            <PrivateKey format=\"pem\">\n");
        sb.append(indentPem("PRIVATE KEY", priv.getEncoded(), "                "));
        sb.append("            </PrivateKey>\n");
        sb.append("            <CertificateChain>\n");
        sb.append("                <NumberOfCertificates>").append(chain.size()).append("</NumberOfCertificates>\n");
        for (X509Certificate c : chain) {
            sb.append("                <Certificate format=\"pem\">\n");
            sb.append(indentPem("CERTIFICATE", c.getEncoded(), "                    "));
            sb.append("                </Certificate>\n");
        }
        sb.append("            </CertificateChain>\n");
        sb.append("        </Key>\n");
        sb.append("    </Keybox>\n");
        sb.append("</AndroidAttestation>\n");
        return sb.toString();
    }

    private static String indentPem(String label, byte[] der, String prefix) {
        String b64 = Base64.getEncoder().encodeToString(der);
        StringBuilder sb = new StringBuilder();
        sb.append(prefix).append("-----BEGIN ").append(label).append("-----\n");
        for (int i = 0; i < b64.length(); i += 64) {
            sb.append(prefix).append(b64, i, Math.min(i + 64, b64.length())).append('\n');
        }
        sb.append(prefix).append("-----END ").append(label).append("-----\n");
        return sb.toString();
    }

    private static void writeAtomic(File target, String content) throws IOException {
        File absTarget = target.getAbsoluteFile();
        File parent = absTarget.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        File tmp = new File(parent, ".keybox.xml.tmp");
        try (OutputStream os = new FileOutputStream(tmp)) {
            os.write(content.getBytes(StandardCharsets.UTF_8));
            os.flush();
        }
        tmp.setReadable(false, false);
        tmp.setReadable(true, true);
        tmp.setWritable(false, false);
        tmp.setWritable(true, true);
        try {
            Files.move(tmp.toPath(), absTarget.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            Files.move(tmp.toPath(), absTarget.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static byte[] httpPost(String urlStr, byte[] body) throws Exception {
        HttpsURLConnection conn = (HttpsURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(TIMEOUT_MS);
        conn.setReadTimeout(TIMEOUT_MS);
        conn.setDoOutput(true);
        conn.setUseCaches(false);
        conn.setRequestProperty("Content-Type", "application/cbor");
        conn.setRequestProperty("Accept", "application/cbor");
        conn.setRequestProperty("User-Agent", USER_AGENT);
        try {
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body);
            }
            int status = conn.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) {
                String code = (status == 444) ? "device_not_registered" : ("http_" + status);
                throw new ProvisionException(code, "Google RKP returned HTTP " + status);
            }
            try (InputStream is = conn.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int total = 0;
                int n;
                while ((n = is.read(buf)) >= 0) {
                    total += n;
                    if (total > MAX_RESPONSE_BYTES) {
                        throw new ProvisionException("invalid_response", "RKP response exceeded size limit");
                    }
                    out.write(buf, 0, n);
                }
                return out.toByteArray();
            }
        } finally {
            conn.disconnect();
        }
    }

    // ── Keybox Status Inspection ─────────────────────────────────────────────
    private static final class KeyboxInfo {
        boolean exists;
        String deviceId = "";
        int certCount;
        String subject = "";
        String issuer = "";
        String notBefore = "";
        String notAfter = "";
        long remainingMs = -1;
        String state = "missing";
    }

    private static KeyboxInfo inspectKeybox(File file) {
        KeyboxInfo info = new KeyboxInfo();
        if (!file.isFile()) return info;
        info.exists = true;
        try {
            String xml = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            Matcher dm = Pattern.compile("DeviceID=\"([^\"]+)\"").matcher(xml);
            if (dm.find()) info.deviceId = dm.group(1);

            Matcher cm = Pattern.compile("-----BEGIN CERTIFICATE-----(.*?)-----END CERTIFICATE-----", Pattern.DOTALL).matcher(xml);
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            X509Certificate leaf = null;
            while (cm.find()) {
                String clean = cm.group(1).replaceAll("\\s+", "");
                byte[] der = Base64.getDecoder().decode(clean);
                X509Certificate cert = (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(der));
                if (leaf == null) leaf = cert;
                info.certCount++;
            }
            if (leaf != null) {
                info.subject = leaf.getSubjectX500Principal().getName();
                info.issuer = leaf.getIssuerX500Principal().getName();
                info.notBefore = formatUtc(leaf.getNotBefore());
                info.notAfter = formatUtc(leaf.getNotAfter());
                info.remainingMs = leaf.getNotAfter().getTime() - System.currentTimeMillis();
                if (info.remainingMs <= 0) {
                    info.state = "expired";
                } else if (info.remainingMs <= RENEW_WINDOW_MS) {
                    info.state = "expiring";
                } else {
                    info.state = "valid";
                }
            } else {
                info.state = "invalid";
            }
        } catch (Exception e) {
            info.state = "error";
        }
        return info;
    }

    private static void printStatus(File file, boolean json) {
        KeyboxInfo info = inspectKeybox(file);
        long hours = info.remainingMs > 0 ? info.remainingMs / 3600_000L : 0;
        if (json) {
            System.out.println("{"
                + "\"exists\":" + info.exists
                + ",\"state\":\"" + escJson(info.state) + "\""
                + ",\"deviceId\":\"" + escJson(info.deviceId) + "\""
                + ",\"certCount\":" + info.certCount
                + ",\"subject\":\"" + escJson(info.subject) + "\""
                + ",\"issuer\":\"" + escJson(info.issuer) + "\""
                + ",\"notBefore\":\"" + escJson(info.notBefore) + "\""
                + ",\"notAfter\":\"" + escJson(info.notAfter) + "\""
                + ",\"remainingHours\":" + hours
                + "}");
        } else {
            System.out.println("State     : " + info.state);
            System.out.println("DeviceID  : " + (info.deviceId.isEmpty() ? "(none)" : info.deviceId));
            System.out.println("Certs     : " + info.certCount);
            if (info.certCount > 0) {
                System.out.println("Subject   : " + info.subject);
                System.out.println("Issuer    : " + info.issuer);
                System.out.println("Valid From: " + info.notBefore);
                System.out.println("Valid To  : " + info.notAfter + " (" + hours + "h left)");
            }
        }
    }

    // ── Minimal CBOR Encoder / Decoder ───────────────────────────────────────
    private static void cborHeader(int major, long val, ByteArrayOutputStream out) {
        int m = major << 5;
        if (val < 24) {
            out.write((int) (m | val));
        } else if (val <= 0xffL) {
            out.write(m | 24);
            out.write((int) val);
        } else if (val <= 0xffffL) {
            out.write(m | 25);
            out.write((int) ((val >> 8) & 0xff));
            out.write((int) (val & 0xff));
        } else if (val <= 0xffffffffL) {
            out.write(m | 26);
            for (int i = 24; i >= 0; i -= 8) out.write((int) ((val >> i) & 0xff));
        } else {
            out.write(m | 27);
            for (int i = 56; i >= 0; i -= 8) out.write((int) ((val >> i) & 0xff));
        }
    }

    private static void cborMapHeader(int len, ByteArrayOutputStream out) { cborHeader(5, len, out); }
    private static void cborUnsigned(long val, ByteArrayOutputStream out) { cborHeader(0, val, out); }
    private static void cborText(String s, ByteArrayOutputStream out) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        cborHeader(3, b.length, out);
        out.write(b, 0, b.length);
    }

    private static final class CborReader {
        private final byte[] buf;
        private int pos;
        CborReader(byte[] buf) { this.buf = buf; }

        Object readValue(int depth) throws Exception {
            if (depth > 32) throw new ProvisionException("invalid_response", "CBOR depth limit");
            if (pos >= buf.length) throw new ProvisionException("invalid_response", "Truncated CBOR");
            int head = buf[pos++] & 0xff;
            int major = head >> 5;
            int info = head & 0x1f;
            long arg = readArg(info);
            switch (major) {
                case 0: return arg;
                case 1: return -1L - arg;
                case 2: return take((int) arg);
                case 3: return new String(take((int) arg), StandardCharsets.UTF_8);
                case 4: {
                    List<Object> list = new ArrayList<>((int) Math.min(arg, 64));
                    for (long i = 0; i < arg; i++) list.add(readValue(depth + 1));
                    return list;
                }
                case 5: {
                    List<Object> pairs = new ArrayList<>();
                    for (long i = 0; i < arg; i++) {
                        pairs.add(readValue(depth + 1));
                        pairs.add(readValue(depth + 1));
                    }
                    return pairs;
                }
                case 6: return readValue(depth + 1);
                case 7: return info == 21 ? Boolean.TRUE : (info == 20 ? Boolean.FALSE : null);
                default: throw new ProvisionException("invalid_response", "Unsupported CBOR major " + major);
            }
        }

        private long readArg(int info) throws Exception {
            if (info < 24) return info;
            if (info == 24) return take(1)[0] & 0xffL;
            if (info == 25) {
                byte[] b = take(2);
                return ((b[0] & 0xffL) << 8) | (b[1] & 0xffL);
            }
            if (info == 26) {
                byte[] b = take(4);
                return ((b[0] & 0xffL) << 24) | ((b[1] & 0xffL) << 16) | ((b[2] & 0xffL) << 8) | (b[3] & 0xffL);
            }
            if (info == 27) {
                byte[] b = take(8);
                long v = 0;
                for (byte x : b) v = (v << 8) | (x & 0xffL);
                return v;
            }
            throw new ProvisionException("invalid_response", "Indefinite CBOR length unsupported");
        }

        private byte[] take(int n) throws Exception {
            if (n < 0 || pos + n > buf.length) throw new ProvisionException("invalid_response", "Truncated CBOR bytes");
            byte[] slice = Arrays.copyOfRange(buf, pos, pos + n);
            pos += n;
            return slice;
        }
    }

    // ── Utilities ────────────────────────────────────────────────────────────
    private static String readProp(String key) {
        try {
            Process p = new ProcessBuilder("/system/bin/getprop", key).start();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line = br.readLine();
                p.waitFor();
                return line != null ? line.trim() : "";
            }
        } catch (Exception e) {
            return "";
        }
    }

    private static byte[] fixed32(BigInteger v) {
        byte[] raw = v.toByteArray();
        byte[] out = new byte[32];
        if (raw.length == 32) return raw;
        if (raw.length > 32) {
            System.arraycopy(raw, raw.length - 32, out, 0, 32);
        } else {
            System.arraycopy(raw, 0, out, 32 - raw.length, raw.length);
        }
        return out;
    }

    private static String toHex(byte[] b) {
        char[] hex = "0123456789abcdef".toCharArray();
        char[] out = new char[b.length * 2];
        for (int i = 0; i < b.length; i++) {
            int v = b[i] & 0xff;
            out[i * 2] = hex[v >>> 4];
            out[i * 2 + 1] = hex[v & 0x0f];
        }
        return new String(out);
    }

    private static byte[] fromHex(String s) throws Exception {
        if ((s.length() & 1) != 0) throw new ProvisionException("invalid_ta_response", "Odd hex length");
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(s.charAt(i * 2), 16);
            int lo = Character.digit(s.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) throw new ProvisionException("invalid_ta_response", "Invalid hex char");
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    private static String extractJsonString(String json, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"((?:\\\\.|[^\"])*)\"").matcher(json);
        if (!m.find()) return null;
        return m.group(1).replace("\\\"", "\"").replace("\\\\", "\\");
    }

    private static Integer extractJsonInt(String json, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(-?\\d+)").matcher(json);
        return m.find() ? Integer.valueOf(m.group(1)) : null;
    }

    private static String formatUtc(Date d) {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
        return sdf.format(d);
    }

    private static String escJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "");
    }
}
