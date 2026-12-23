// 文件版本：V0.01
// 第十八批 ES 段第 750 条 750-R1、750-R6（规矩 78、79）：授权 U 盘插在操作员自己电脑上时，由网页读盘签名、在新盘上做钥匙。
// 私钥和业务密钥只在用的那一刻读进内存：不进页面状态、不存浏览器、不发给后端。

declare global {
  interface Window {
    /** 选文件夹的系统窗口：只有电脑版 Edge、Chrome 在 https 下才有，类型库没收。 */
    showDirectoryPicker?: (options?: { mode?: "read" | "readwrite" }) => Promise<FileSystemDirectoryHandle>;
  }
}

/** 用盘里的私钥签一段文本，给出 Base64。 */
export type MasterSigner = (text: string) => Promise<string>;

export type KeyDrive = {
  sign: MasterSigner; publicKey: string; fingerprint: string; keyText: string; keystore: ArrayBuffer; keystoreDigest: string;
};

const DRIVE_UNREADABLE = "读不到 U 盘，请重新插好再选";

const base64 = (bytes: ArrayBuffer) => btoa(String.fromCharCode(...new Uint8Array(bytes)));
const sha256 = async (bytes: ArrayBuffer) =>
  Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256", bytes)), (byte) => byte.toString(16).padStart(2, "0")).join("");

/** 读写盘失败时浏览器给的是英文，一律换成中文。 */
async function onDrive<T>(message: string, work: () => Promise<T>): Promise<T> {
  try {
    return await work();
  } catch {
    throw new Error(message);
  }
}

async function importPrivateKey(pem: string, extractable: boolean): Promise<CryptoKey> {
  try {
    const der = Uint8Array.from(atob(pem.replace(/-----[^-]+-----/g, "")), (char) => char.charCodeAt(0));
    return await crypto.subtle.importKey("pkcs8", der, "Ed25519", extractable, ["sign"]);
  } catch (error) {
    throw new Error((error as Error).name === "NotSupportedError"
      ? "这个浏览器太旧，请用新版 Edge 或 Chrome" : "选的不是能用的钥匙文件；以前带口令做的盘要重做");
  }
}

const signWith = (key: CryptoKey): MasterSigner => async (text) =>
  base64(await crypto.subtle.sign("Ed25519", key, new TextEncoder().encode(text)));

export async function signerFromKeyText(pem: string): Promise<MasterSigner> {
  return signWith(await importPrivateKey(pem, false));
}

export async function signerFromKeyFile(file: File): Promise<MasterSigner> {
  return signerFromKeyText(await onDrive(DRIVE_UNREADABLE, () => file.text()));
}

// 直接选到 complex-keys 文件夹的也认：再套一层写进去的话，下次照提示选文件选到的是外层那把旧钥匙。
const keysFolder = async (drive: FileSystemDirectoryHandle, create = false) =>
  drive.name === "complex-keys" ? drive : drive.getDirectoryHandle("complex-keys", { create });
const readFile = async (folder: FileSystemDirectoryHandle, name: string) => (await folder.getFileHandle(name)).getFile();

/** 读整张盘；公钥、指纹、业务密钥摘要都从盘上现算，算法与 ops/keyvault 和后端相同。 */
export async function readDrive(drive: FileSystemDirectoryHandle): Promise<KeyDrive> {
  const { keyText, keystore } = await onDrive(DRIVE_UNREADABLE, async () => {
    const folder = await keysFolder(drive);
    return { keyText: await (await readFile(folder, "master_authority.key")).text(), keystore: await (await readFile(folder, "keystore.env")).arrayBuffer() };
  });
  const key = await importPrivateKey(keyText, true);
  const { x } = await crypto.subtle.exportKey("jwk", key);
  const spki = await crypto.subtle.exportKey("spki", await crypto.subtle.importKey("jwk", { kty: "OKP", crv: "Ed25519", x }, "Ed25519", true, ["verify"]));
  return {
    sign: signWith(key), publicKey: base64(spki), fingerprint: (await sha256(spki)).slice(0, 16),
    keyText, keystore, keystoreDigest: await sha256(keystore),
  };
}

/** 在新盘上做一把新钥匙，业务密钥从旧盘抄过去、不经过网络；盘上别的文件不动。 */
export async function makeDrive(old: KeyDrive, drive: FileSystemDirectoryHandle, activeFingerprint: string): Promise<void> {
  // 写盘之前必须核：两张盘选反时，要写的那张就是唯一有效的钥匙，写了就谁都进不去。
  if (old.fingerprint !== activeFingerprint) throw new Error("选作旧 U 盘的不是当前有效的授权 U 盘，请核对两张 U 盘有没有选反");
  const present = await keysFolder(drive).then((folder) => readFile(folder, "master_authority.key")).then((file) => file.text()).catch(() => "");
  if (present === old.keyText) throw new Error("两次选的是同一张 U 盘");
  const { privateKey } = await crypto.subtle.generateKey("Ed25519", true, ["sign", "verify"]);
  const pem = `-----BEGIN PRIVATE KEY-----\n${base64(await crypto.subtle.exportKey("pkcs8", privateKey))}\n-----END PRIVATE KEY-----\n`;
  await onDrive("新 U 盘写不进去，请重新插好再选；浏览器问能不能往盘里写时点允许", async () => {
    const folder = await keysFolder(drive, true);
    for (const [name, content] of [["keystore.env", old.keystore], ["master_authority.key", pem]] as const) {
      const writer = await (await folder.getFileHandle(name, { create: true })).createWritable();
      await writer.write(content);
      await writer.close();
    }
  });
}
