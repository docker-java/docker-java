package com.github.dockerjava.guardrails;

import com.github.dockerjava.core.LocalDirectorySSLConfig;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Date;
import java.util.concurrent.TimeUnit;

/**
 * Creates the files that Docker expects in {@code DOCKER_CERT_PATH}. They are made for every run, so that they don't expire.
 */
final class Certificates {

    /**
     * Holds a key pair that is good for the client and the server, and that both of them trust.
     */
    static final File DIRECTORY = create();

    static final LocalDirectorySSLConfig SSL_CONFIG = new LocalDirectorySSLConfig(DIRECTORY.getPath());

    private Certificates() {
    }

    private static File create() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            KeyPair keyPair = generator.generateKeyPair();

            long now = System.currentTimeMillis();
            X500Name name = new X500Name("CN=localhost");
            X509v3CertificateBuilder certificate = new JcaX509v3CertificateBuilder(name, BigInteger.valueOf(now),
                new Date(now - TimeUnit.DAYS.toMillis(1)), new Date(now + TimeUnit.DAYS.toMillis(1)), name, keyPair.getPublic());
            certificate.addExtension(Extension.basicConstraints, true, new BasicConstraints(true));
            certificate.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(new GeneralName[] {
                new GeneralName(GeneralName.dNSName, "localhost"), new GeneralName(GeneralName.iPAddress, "127.0.0.1")
            }));
            Object signed = certificate.build(new JcaContentSignerBuilder("SHA256withRSA").build(keyPair.getPrivate()));

            File directory = Files.createTempDirectory("certificates").toFile();
            directory.deleteOnExit();
            write(new File(directory, "ca.pem"), signed);
            write(new File(directory, "cert.pem"), signed);
            write(new File(directory, "key.pem"), keyPair.getPrivate());
            return directory;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void write(File file, Object content) throws IOException {
        file.deleteOnExit();
        try (JcaPEMWriter writer = new JcaPEMWriter(new FileWriter(file))) {
            writer.writeObject(content);
        }
    }
}
