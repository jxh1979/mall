// 文件版本：V0.01
package com.complex.platform.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.complex.platform.auth.ServerUsbKey.KeyProof;
import com.complex.platform.common.api.ApiException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 第十八批 ES 段第 750 条 750-R3（规矩 78、79）：盘插在服务器上时后端当场读盘签、当场做新盘。跑仓里真实的 ops/keyvault/usb-key.sh，
 * U 盘是临时目录，找盘和挂载用假命令，不碰真盘。
 */
public class ServerUsbKeyTests {

    private static final String TEXT = "challenge-一次性";

    @TempDir
    Path server;
    private ServerUsbKey usb;
    private final KeyPair active = keyPair();
    private final String activeFingerprint = MasterAuthorityService.fingerprint(active.getPublic());

    @BeforeEach
    void setUp() throws Exception {
        usb = new ServerUsbKey(fakeServer(server));
    }

    @Test
    void signsWithTheActiveDriveAmongThoseInserted() throws Exception {
        insertDrive(server, "OLD", keyPair(), keystore("旧"));
        insertDrive(server, "ACTIVE", active, keystore("现"));

        KeyProof proof = usb.sign(activeFingerprint, TEXT);

        assertThat(proof.publicKey()).isEqualTo(Base64.getEncoder().encodeToString(active.getPublic().getEncoded()));
        assertThat(proof.keystoreDigest()).isEqualTo(sha256(keystore("现").getBytes()));
        assertThat(MasterAuthorityService.verifySignature(active.getPublic(), TEXT, proof.signature())).isTrue();
    }

    @Test
    void refusesWhenTheActiveDriveIsNotInserted() throws Exception {
        assertRejected("MASTER_KEY_NOT_ON_SERVER", () -> usb.sign(activeFingerprint, TEXT));
        insertDrive(server, "OLD", keyPair(), keystore("旧"));
        assertRejected("MASTER_KEY_NOT_ON_SERVER", () -> usb.sign(activeFingerprint, TEXT));
    }

    @Test
    void makesTheNewKeyOnTheOtherDriveAndKeepsSecretsOffTheCommandLine() throws Exception {
        Path activeDrive = insertDrive(server, "ACTIVE", active, keystore("现"));
        String before = Files.readString(activeDrive.resolve("master_authority.key")) + Files.readString(activeDrive.resolve("keystore.env"));
        Path blank = Files.createDirectories(server.resolve("media/BLANK"));

        KeyProof proof = usb.make(activeFingerprint, TEXT, keystore("现"));

        assertThat(proof.publicKey()).isNotEqualTo(Base64.getEncoder().encodeToString(active.getPublic().getEncoded()));
        assertThat(MasterAuthorityService.verifySignature(MasterAuthorityService.parsePublicKey(proof.publicKey()), TEXT, proof.signature())).isTrue();
        assertThat(proof.keystoreDigest()).isEqualTo(sha256(keystore("现").getBytes()));
        assertThat(blank.resolve("complex-keys/keystore.env")).hasContent(keystore("现"));
        assertThat(Files.readString(activeDrive.resolve("master_authority.key")) + Files.readString(activeDrive.resolve("keystore.env")))
                .isEqualTo(before);
        assertThat(Files.readString(server.resolve("args.log"))).isEqualTo("make\n" + activeFingerprint + "\n" + TEXT + "\n");
    }

    @Test
    void refusesToOverwriteTheActiveDrive() throws Exception {
        Path activeDrive = insertDrive(server, "ACTIVE", active, keystore("现"));
        String before = Files.readString(activeDrive.resolve("master_authority.key"));
        assertRejected("MASTER_KEY_NEW_USB_NOT_READY", () -> usb.make(activeFingerprint, TEXT, keystore("现")));
        assertThat(activeDrive.resolve("master_authority.key")).hasContent(before);
    }

    @Test
    void reportsAFailureWhenTheReaderCannotRun() {
        assertRejected("MASTER_KEY_SERVER_USB_FAILED", () -> new ServerUsbKey("/no/such/usb-key.sh").sign(activeFingerprint, TEXT));
        assertRejected("MASTER_KEY_SERVER_USB_FAILED", () -> new ServerUsbKey("/bin/false").sign(activeFingerprint, TEXT));
    }

    private static void assertRejected(String code, org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.code()).isEqualTo(code);
            assertThat(e.status().value()).isEqualTo(409);
        });
    }

    /** 拿临时目录冒充服务器：media 下每个目录是一张插着的盘，挂载命令都是空的。返回给 complex.auth.master.usb-command 用的命令。 */
    public static String fakeServer(Path root) throws IOException {
        assertThat(root.toRealPath().toString()).doesNotMatch("^/(media|run/media|mnt)(/.*)?$");
        Files.createDirectories(root.resolve("media"));
        Files.createDirectories(root.resolve("run"));
        Path bin = Files.createDirectories(root.resolve("bin"));
        script(bin.resolve("lsblk"), "for d in \"$COMPLEX_INSTALL_ROOT\"/media/*; do [ -d \"$d\" ] && echo \"/dev/sdx1 1 part /media/${d##*/}\"; done; exit 0");
        for (String name : new String[] {"mount", "umount", "sync"}) {
            script(bin.resolve(name), "exit 0");
        }
        return script(root.resolve("usb-key"), "printf '%s\\n' \"$@\" > '" + root + "/args.log'\n"
                + "export COMPLEX_INSTALL_ROOT='" + root + "' PATH='" + bin + "':\"$PATH\"\n"
                + "exec bash '" + Path.of("../ops/keyvault/usb-key.sh").toRealPath() + "' \"$@\"").toString();
    }

    /** 往冒充的服务器上插一张已有钥匙的盘，返回盘里的 complex-keys 目录。 */
    public static Path insertDrive(Path root, String name, KeyPair key, String keystore) throws IOException {
        Path dir = Files.createDirectories(root.resolve("media/" + name + "/complex-keys"));
        Files.writeString(dir.resolve("master_authority.key"), "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getEncoder().encodeToString(key.getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----\n");
        Files.writeString(dir.resolve("keystore.env"), keystore);
        return dir;
    }

    /** 按 ops/keyvault/keys.list 的顺序拼一份业务密钥母本。 */
    public static String keystore(String mark) throws IOException {
        return Files.readAllLines(Path.of("../ops/keyvault/keys.list")).stream()
                .filter(line -> !line.isBlank() && !line.startsWith("#"))
                .map(name -> name + "=" + mark + "-测试业务密钥-" + name + "\n").collect(Collectors.joining());
    }

    private static Path script(Path file, String body) throws IOException {
        Files.writeString(file, "#!/bin/bash\n" + body + "\n");
        assertThat(file.toFile().setExecutable(true)).isTrue();
        return file;
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static KeyPair keyPair() {
        try {
            return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }
}
