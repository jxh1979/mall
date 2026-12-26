// 文件版本：V0.01
import { expect, it } from "vitest";
import { accountText, accountTextById } from "./ids";

const STAFF = { id: "usr_1", username: "staff_staff_0f8fad5b-d9cb-469f-a165-70867728950e", staffName: "张三" };
const PLAIN = { id: "usr_2", username: "ops-admin" };

it("规矩 40：写到人写姓名（账号），系统拼的长账号只留尾 8 位；没有姓名写登录名；最高权限写最高权限", () => {
  expect(accountText(STAFF)).toBe("张三（…7728950e）");
  expect(accountText({ ...PLAIN, staffName: "李四" })).toBe("李四（ops-admin）");
  expect(accountText(PLAIN)).toBe("ops-admin");
  expect(accountText({ ...STAFF, staffName: null })).toBe("…7728950e");
  expect(accountText({ id: "usr_master_authority", username: "master-authority" })).toBe("最高权限");
});

it("只有编号时按账号清单找；清单里没有的只露尾 8 位，最高权限不在清单也认得", () => {
  expect(accountTextById([STAFF, PLAIN], "usr_1")).toBe("张三（…7728950e）");
  expect(accountTextById([], "usr_master_authority")).toBe("最高权限");
  expect(accountTextById([PLAIN], "usr_not_in_list")).toBe("…_in_list");
});
