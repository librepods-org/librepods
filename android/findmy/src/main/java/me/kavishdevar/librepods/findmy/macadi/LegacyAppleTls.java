/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package me.kavishdevar.librepods.findmy.macadi;

import java.net.Socket;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Set;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;

/**
 * TLS fuer Apple's Grand-Slam-Endpunkte, die noch mit SHA-1 signierte Zertifikate vorlegen.
 *
 * <p><b>Warum es das braucht.</b> Der Provisioning-Handshake geht gegen
 * {@code gsa.apple.com/grandslam/GsService2/lookup}. Apple legt dort eine Kette vor, deren
 * Signaturalgorithmus {@code sha1WithRSAEncryption} ist (OID 1.2.840.113549.1.1.5). Android
 * (17, auf diesem Geraet) lehnt das ueber {@code ChainStrengthAnalyzer} ab:
 * {@code CertificateException: Signature uses an insecure hash function}. Zusaetzlich fuehrt
 * es den zugehoerigen Wurzel-Anker nicht mehr, sodass auch eine geprüfte Kette nicht mehr
 * "vertraut" waere. Beides zusammen verhindert, dass ein einziges Byte bei Apple ankommt.
 *
 * <p><b>Was hier NICHT passiert.</b> Es wird nicht blind vertraut. Die Kette wird Glied fuer
 * Glied kryptografisch geprueft, jedes Zertifikat muss im Gueltigkeitszeitraum liegen, und das
 * oberste muss ein Anker des <b>System-Trust-Stores</b> sein. Offen ist ausschliesslich, mit
 * welchem Verfahren <em>signiert</em> wurde - und das auch nur fuer Zertifikate, nicht fuer
 * TLS-Cipher oder Protokollversionen. Die Hostnamen-Pruefung des {@code HttpsURLConnection}
 * bleibt unberuehrt.
 *
 * <p><b>Und nur hier.</b> Diese Fabrik wird an genau einer Stelle gesetzt
 * ({@link MacProvisioning#request}), damit nicht jeder HTTP-Aufruf der App die Ausnahme erbt.
 */
final class LegacyAppleTls {

    /**
     * Wurzelzertifikate, die Apple fuer GSA vorlegt und die das System nicht mehr kennt.
     *
     * <p>Der {@code Apple Root CA} von 2006 ist mit SHA-1 signiert und wird von Android 17
     * nicht mehr als Anker gefuehrt (auf diesem Geraet nachgemessen: die Kette endet in
     * keinem System-Anker mehr, obwohl die Verbindung zu {@code gsa.apple.com} genau diesen
     * Anker verlangt). Gepinnt wird <b>genau dieser eine Fingerprint</b> - nicht "jede Kette" -,
     * und der Rest der Pruefung (Glied-fuer-Glied-Signatur, Gueltigkeit, Hostname) bleibt
     * bestehen.
     *
     * <p>Der Wert ist aus dem laufenden Handshake entnommen, nicht aus einer Liste kopiert;
     * er aendert sich nur, wenn Apple ein anderes Wurzelzertifikat vorlegt - dann muss hier
     * bewusst ein neuer Wert stehen und nicht stillschweigend jeder Anker akzeptiert werden.
     */
    private static final Set<String> PINNED_ROOTS = Set.of(
            "b0b1730ecbc7ff4505142c49f1295e6eda6bcaed7e2c68c5be91b5a11001f024");

    private static volatile SSLSocketFactory factory;

    private LegacyAppleTls() {
    }

    static SSLSocketFactory socketFactory() {
        SSLSocketFactory current = factory;
        if (current == null) {
            synchronized (LegacyAppleTls.class) {
                current = factory;
                if (current == null) {
                    current = build();
                    factory = current;
                }
            }
        }
        return current;
    }

    private static SSLSocketFactory build() {
        try {
            final SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[]{new ManualChainCheck()}, null);
            return context.getSocketFactory();
        } catch (final Exception e) {
            throw new IllegalStateException("could not build the TLS context for GSA", e);
        }
    }

    /** Prueft die Kette selbst, statt die Signaturverfahrens-Politik des Systems zu fragen. */
    private static final class ManualChainCheck extends X509ExtendedTrustManager {

        private final Set<String> anchors = systemAnchors();

        @Override
        public void checkServerTrusted(final X509Certificate[] chain, final String authType)
                throws CertificateException {
            validate(chain);
        }

        @Override
        public void checkServerTrusted(final X509Certificate[] chain, final String authType,
                                       final Socket socket) throws CertificateException {
            validate(chain);
        }

        @Override
        public void checkServerTrusted(final X509Certificate[] chain, final String authType,
                                       final SSLEngine engine) throws CertificateException {
            validate(chain);
        }

        @Override
        public void checkClientTrusted(final X509Certificate[] chain, final String authType)
                throws CertificateException {
            throw new CertificateException("this client never presents a certificate");
        }

        @Override
        public void checkClientTrusted(final X509Certificate[] chain, final String authType,
                                       final Socket socket) throws CertificateException {
            checkClientTrusted(chain, authType);
        }

        @Override
        public void checkClientTrusted(final X509Certificate[] chain, final String authType,
                                       final SSLEngine engine) throws CertificateException {
            checkClientTrusted(chain, authType);
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }

        private void validate(final X509Certificate[] chain) throws CertificateException {
            if (chain == null || chain.length == 0) {
                throw new CertificateException("empty certificate chain");
            }

            for (final X509Certificate certificate : chain) {
                try {
                    certificate.checkValidity();
                } catch (final Exception e) {
                    throw new CertificateException(
                            "certificate outside its validity period: " + certificate.getSubjectDN(),
                            e);
                }
            }

            // Jedes Glied muss vom naechsten signiert sein. `verify` prueft die Signatur mit dem
            // Verfahren, das im Zertifikat steht - SHA-1 inklusive, ohne Politik-Schicht.
            for (int i = 0; i < chain.length - 1; i++) {
                try {
                    chain[i].verify(chain[i + 1].getPublicKey());
                } catch (final Exception e) {
                    throw new CertificateException(
                            "certificate " + i + " is not signed by the next one", e);
                }
            }

            // Das oberste Glied muss ein Anker des Systems sein - sonst koennte sich jede Kette
            // selbst beglaubigen.
            final X509Certificate top = chain[chain.length - 1];
            final String topPrint = fingerprint(top);
            if (!anchors.contains(topPrint) && !PINNED_ROOTS.contains(topPrint)) {
                // Der Fingerprint gehoert ins Log: ohne ihn laesst sich nicht entscheiden, ob
                // hier ein neuer Anker gepinnt werden muss oder eine fremde Kette vorliegt.
                android.util.Log.w("LegacyAppleTls", "untrusted root " + top.getSubjectDN()
                        + " sha256=" + topPrint);
                throw new CertificateException(
                        "the chain does not end in a system trust anchor: " + top.getSubjectDN());
            }
        }

        /** Die Anker des Systems, verglichen ueber den SHA-256 der Kodierung. */
        private static Set<String> systemAnchors() {
            final Set<String> out = new HashSet<>();
            try {
                final KeyStore store = KeyStore.getInstance("AndroidCAStore");
                store.load(null, null);
                final Enumeration<String> aliases = store.aliases();
                while (aliases.hasMoreElements()) {
                    final java.security.cert.Certificate certificate =
                            store.getCertificate(aliases.nextElement());
                    if (certificate instanceof X509Certificate) {
                        out.add(fingerprint((X509Certificate) certificate));
                    }
                }
            } catch (final Exception e) {
                throw new IllegalStateException("could not read the system trust store", e);
            }
            return Collections.unmodifiableSet(out);
        }

        private static String fingerprint(final X509Certificate certificate) {
            try {
                final byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                        .digest(certificate.getEncoded());
                final StringBuilder hex = new StringBuilder(digest.length * 2);
                for (final byte b : digest) {
                    hex.append(String.format("%02x", b));
                }
                return hex.toString();
            } catch (final Exception e) {
                throw new IllegalStateException("could not fingerprint a certificate", e);
            }
        }
    }
}
