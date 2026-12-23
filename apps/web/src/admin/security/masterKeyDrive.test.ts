// 文件版本：V0.01
import { describe, expect, it } from "vitest";
import { freshKey, memoryDrive, SAMPLE_FINGERPRINT, SAMPLE_KEY, SAMPLE_PUBLIC_KEY, verifies } from "../../test/masterKeyFixtures";
import { makeDrive, readDrive, signerFromKeyText } from "./masterKeyDrive";

// 第十八批 ES 段第 750 条 750-R1、750-R6（规矩 78、79）：盘插在操作员电脑上时，由网页读盘签名、在新盘上做钥匙。
const KEYSTORE = "KEY_ONE=甲-测试业务密钥\nKEY_TWO=乙-测试业务密钥\n";

describe("读盘里的钥匙文件签名", () => {
  it("openssl 做的钥匙能读，签出来能用公钥验过", async () => {
    const sign = await signerFromKeyText(SAMPLE_KEY);
    expect(await verifies(SAMPLE_PUBLIC_KEY, "挑战-1", await sign("挑战-1"))).toBe(true);
  });

  it("不是钥匙文件、以前带口令的盘：说清楚要重做", async () => {
    for (const text of ["", "随便一个文件", "Salted__\u0001\u0002", SAMPLE_KEY.replace("MC4C", "MC5C")]) {
      await expect(signerFromKeyText(text)).rejects.toThrow("选的不是能用的钥匙文件；以前带口令做的盘要重做");
    }
  });

  it("浏览器不认这种钥匙：提示换新版浏览器", async () => {
    const original = crypto.subtle.importKey;
    crypto.subtle.importKey = async () => { throw new DOMException("Algorithm: Unrecognized name", "NotSupportedError"); };
    try {
      await expect(signerFromKeyText(SAMPLE_KEY)).rejects.toThrow("这个浏览器太旧，请用新版 Edge 或 Chrome");
    } finally {
      crypto.subtle.importKey = original;
    }
  });
});

describe("读整张盘", () => {
  it("公钥、指纹、业务密钥摘要都从盘上算出来，与 openssl 算的一致", async () => {
    const drive = await readDrive(memoryDrive("KEY", { "master_authority.key": SAMPLE_KEY, "keystore.env": "A=1\n" }).handle);
    expect(drive.publicKey).toBe(SAMPLE_PUBLIC_KEY);
    expect(drive.fingerprint).toBe(SAMPLE_FINGERPRINT);
    expect(drive.keystoreDigest).toBe("91d6a3d55e9fea7911c537afae6607c77fa8bc0f3a76c375e104ac5a8cfa84db");
    expect(await verifies(SAMPLE_PUBLIC_KEY, "挑战-2", await drive.sign("挑战-2"))).toBe(true);
  });

  it("盘拔了或选错了文件夹：中文提示重新选", async () => {
    await expect(readDrive(memoryDrive("KEY").handle)).rejects.toThrow("读不到 U 盘，请重新插好再选");
  });
});

describe("在新盘上做钥匙", () => {
  const activeDrive = () => memoryDrive("OLD", { "master_authority.key": SAMPLE_KEY, "keystore.env": KEYSTORE });

  it("写出两个文件：新钥匙与旧的不同，业务密钥逐字节照抄；旧盘一个字不动", async () => {
    const active = activeDrive();
    const blank = memoryDrive("NEW");
    await makeDrive(await readDrive(active.handle), blank.handle, SAMPLE_FINGERPRINT);
    expect(Object.keys(blank.files).sort()).toEqual(["keystore.env", "master_authority.key"]);
    expect(blank.files["keystore.env"]).toBe(KEYSTORE);
    expect(active.writes).toEqual([]);
    const made = await readDrive(blank.handle);
    expect(made.publicKey).not.toBe(SAMPLE_PUBLIC_KEY);
    expect(await verifies(made.publicKey, "挑战-3", await made.sign("挑战-3"))).toBe(true);
  });

  it("新盘直接选到 complex-keys 文件夹：写在这个文件夹里，不再套一层", async () => {
    const used = memoryDrive("NEW", { "master_authority.key": await freshKey(), "keystore.env": "OLD=1\n" });
    await makeDrive(await readDrive(activeDrive().handle), used.keysFolder, SAMPLE_FINGERPRINT);
    expect(used.files["keystore.env"]).toBe(KEYSTORE);
  });

  it("两次选了同一张盘：不写", async () => {
    const active = activeDrive();
    await expect(makeDrive(await readDrive(active.handle), active.handle, SAMPLE_FINGERPRINT)).rejects.toThrow("两次选的是同一张 U 盘");
    expect(active.writes).toEqual([]);
  });

  // PGM:868「验证不通过则新钥匙不得启用，旧钥匙仍然有效」：两张盘选反时先写盘，会把唯一有效的那把改掉，谁都进不去。
  it("两张盘选反了：旧的那张不是当前有效的，不写", async () => {
    const active = activeDrive();
    const retired = memoryDrive("RETIRED", { "master_authority.key": await freshKey(), "keystore.env": KEYSTORE });
    await expect(makeDrive(await readDrive(retired.handle), active.handle, SAMPLE_FINGERPRINT))
      .rejects.toThrow("选作旧 U 盘的不是当前有效的授权 U 盘，请核对两张 U 盘有没有选反");
    expect(active.writes).toEqual([]);
  });

  it("新盘写不进去：中文提示", async () => {
    const old = await readDrive(activeDrive().handle);
    const gone = memoryDrive("NEW");
    gone.unplugged = true;
    await expect(makeDrive(old, gone.handle, SAMPLE_FINGERPRINT)).rejects.toThrow("新 U 盘写不进去，请重新插好再选；浏览器问能不能往盘里写时点允许");
  });
});
