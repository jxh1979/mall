// 文件版本：V0.01
// 第十八批 ES 段第 750 条：最高权限钥匙网页用例共用的假 U 盘与一次性钥匙，不碰真盘。

/** RFC 8410 第 10.3 节公开的示例私钥（openssl 生成的 PEM 就是这个格式），不是任何真实钥匙。 */
export const SAMPLE_KEY = pem("MC4CAQAwBQYDK2VwBCIEINTuctv5E1hK1bbY8fdp+K06/nwoy/HU++CXqI9EdVhC");
export const SAMPLE_PUBLIC_KEY = "MCowBQYDK2VwAyEAGb9ECWmEzf6FQbrBZ9w7lshQhqowtrbLDFw4rXAxZuE=";
/** 用 openssl 对上面公钥的 DER 算出来的 SHA-256 前 16 位。 */
export const SAMPLE_FINGERPRINT = "a1e9156054e04fac";

function pem(body: string): string {
  return `-----BEGIN PRIVATE KEY-----\n${body}\n-----END PRIVATE KEY-----\n`;
}

/** 现场生成一把一次性钥匙的 PEM。 */
export async function freshKey(): Promise<string> {
  const { privateKey } = await crypto.subtle.generateKey("Ed25519", true, ["sign", "verify"]);
  return pem(btoa(String.fromCharCode(...new Uint8Array(await crypto.subtle.exportKey("pkcs8", privateKey)))));
}

/** 用后端收到的公钥（SPKI Base64）验签名。 */
export async function verifies(publicKey: string, text: string, signature: string): Promise<boolean> {
  const bytes = (value: string) => Uint8Array.from(atob(value), (char) => char.charCodeAt(0));
  const key = await crypto.subtle.importKey("spki", bytes(publicKey), "Ed25519", false, ["verify"]);
  return crypto.subtle.verify("Ed25519", key, bytes(signature), new TextEncoder().encode(text));
}

/** 内存里的假 U 盘：files 是 complex-keys 文件夹里的内容，writes 记写盘先后，unplugged 置真就读写都失败。 */
export function memoryDrive(name: string, files: Record<string, string> = {}) {
  const drive = { files, writes: [] as string[], unplugged: false, handle: null as unknown as FileSystemDirectoryHandle, keysFolder: null as unknown as FileSystemDirectoryHandle };
  const present = (found: boolean) => {
    if (drive.unplugged || !found) throw new DOMException("A requested file or directory could not be found", "NotFoundError");
  };
  const fileHandle = (file: string) => ({
    getFile: async () => {
      present(file in files);
      return new File([files[file]!], file);
    },
    createWritable: async () => {
      present(true);
      let content = "";
      return {
        write: async (data: string | ArrayBuffer) => { content = typeof data === "string" ? data : new TextDecoder().decode(data); },
        close: async () => { files[file] = content; drive.writes.push(file); },
      };
    },
  });
  drive.keysFolder = {
    name: "complex-keys",
    getFileHandle: async (file: string, options?: { create?: boolean }) => {
      present(file in files || options?.create === true);
      return fileHandle(file);
    },
    getDirectoryHandle: async () => present(false),
  } as unknown as FileSystemDirectoryHandle;
  drive.handle = {
    name,
    getDirectoryHandle: async (folder: string, options?: { create?: boolean }) => {
      present(folder === "complex-keys" && (Object.keys(files).length > 0 || options?.create === true));
      return drive.keysFolder;
    },
  } as unknown as FileSystemDirectoryHandle;
  return drive;
}
