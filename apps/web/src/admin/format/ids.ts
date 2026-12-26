// ID 展示统一助手(对抗审计 C:消除「有的截断有的显全串」不一致)。
// 长 id 只显尾段(足以辨识),完整值放 title 悬停可见;配 .admin-id-cell 等宽。
export function shortId(id: string | null | undefined): string {
  if (!id) return "-";
  return id.length > 8 ? `…${id.slice(-8)}` : id;
}

type AccountRow = { id: string; username: string; staffName?: string | null };

// 规矩 40：写到人一律「姓名（账号）」。系统拼的长账号（staff_staff_、usr_staff_ 加随机串）只留尾 8 位；没有姓名的写登录名；最高权限写「最高权限」。
export function accountText(row: AccountRow): string {
  if (row.id === "usr_master_authority") return "最高权限";
  const code = row.username.length > 36 ? shortId(row.username) : row.username;
  return row.staffName ? `${row.staffName}（${code}）` : code;
}

// 手上只有账号编号时用：到账号清单里找，找不到的只露尾 8 位。
export function accountTextById(users: AccountRow[], id: string): string {
  return accountText(users.find((row) => row.id === id) ?? { id, username: shortId(id) });
}
