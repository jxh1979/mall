// 文件版本：V0.01
package com.complex.platform.auth;

import com.complex.platform.common.api.ApiException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 授权 U 盘插在服务器上时由后端当场读盘（第十八批 ES 段第 750 条 750-R3，规矩 78、79）：每次现起 ops/keyvault/usb-key.sh，
 * 由它以 root 现挂、现签、现卸。私钥不进后端进程，插没插盘每次重新查、不记住。
 */
@Component
class ServerUsbKey {

    /** 一把钥匙的三样：公钥 Base64、盘上业务密钥文件的 SHA-256、对指定文本的签名 Base64。 */
    record KeyProof(String publicKey, String keystoreDigest, String signature) {
    }

    private static final Logger log = LoggerFactory.getLogger(ServerUsbKey.class);
    // 一次更换最多调两次，合计 50 秒，不会先被 nginx 默认的 60 秒断开。
    private static final long TIMEOUT_SECONDS = 25;

    private final List<String> command;

    /** 这一项只为让测试换成临时目录里的假盘，不是给人改的配置。 */
    ServerUsbKey(@Value("${complex.auth.master.usb-command:sudo -n /opt/complex/keyvault/usb-key.sh}") String command) {
        this.command = List.of(command.split(" "));
    }

    /** 用服务器上插着的当前有效那张盘签一段文本。 */
    KeyProof sign(String activeFingerprint, String text) {
        return run("sign", activeFingerprint, text, "");
    }

    /** 在服务器上插着的另一张盘里做一把新钥匙并用它签；业务密钥走标准输入，不进命令行参数（参数本机谁都看得到，sudo 也会记进日志）。 */
    KeyProof make(String activeFingerprint, String text, String keystore) {
        return run("make", activeFingerprint, text, keystore);
    }

    private KeyProof run(String mode, String fingerprint, String text, String input) {
        List<String> line = new ArrayList<>(command);
        line.addAll(List.of(mode, fingerprint, text));
        try {
            Process process = new ProcessBuilder(line).redirectError(ProcessBuilder.Redirect.INHERIT).start();
            try (OutputStream stdin = process.getOutputStream()) {
                stdin.write(input.getBytes(StandardCharsets.UTF_8));
            }
            // 等不到就报失败、不强杀：后端账号杀不掉 root 进程，脚本会自己跑完并卸盘，下一次由它的锁排队。
            if (process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                int exit = process.exitValue();
                String[] proof = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).split("\n");
                if (exit == 0 && proof.length == 3) {
                    return new KeyProof(proof[0], proof[1], proof[2]);
                }
                if (exit == 3) {
                    throw ApiException.conflict("MASTER_KEY_NOT_ON_SERVER",
                            "服务器上没有插着当前有效的授权 U 盘；盘插在这台电脑上的，请选择盘里的钥匙文件");
                }
                if (exit == 4) {
                    throw ApiException.conflict("MASTER_KEY_NEW_USB_NOT_READY",
                            "请在服务器上只插一张要做新钥匙的 U 盘（当前有效的钥匙盘可以同时插着）");
                }
                log.error("[master-authority] 服务器读写授权 U 盘失败：{} 退出码 {}", mode, exit);
            } else {
                log.error("[master-authority] 服务器读写授权 U 盘失败：{} 超过 {} 秒没有结果", mode, TIMEOUT_SECONDS);
            }
        } catch (IOException exception) {
            log.error("[master-authority] 服务器读写授权 U 盘失败：{}", mode, exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
        throw ApiException.conflict("MASTER_KEY_SERVER_USB_FAILED",
                "服务器读写 U 盘失败，请换一张 U 盘或稍后再试；仍不行请联系 IT");
    }
}
