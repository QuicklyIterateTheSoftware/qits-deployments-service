package eu.wohlben.qits.deployments.ingress;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The certificate files the deployer mounts for {@code tls: wildcard}, written by the test: a
 * {@code *.qits.example.test} pair issued by {@link TestCa}, which stands in for a public root.
 */
public final class TlsFiles {

  final Path cert;
  final Path key;

  TlsFiles(Path directory) {
    this.cert = directory.resolve("lets-encrypt.crt");
    this.key = directory.resolve("lets-encrypt.key");
  }

  /** Write a fresh pair with this serial number, valid for 30 days, key first. */
  BigInteger write(long serial) throws Exception {
    TestCa.Issued issued = TestCa.issue(serial, 30, "*.qits.example.test");
    Files.writeString(key, issued.keyPem());
    Files.writeString(cert, issued.chainPem());
    return issued.serial();
  }
}
