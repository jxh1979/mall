// 文件版本：V0.01
import { cnDate } from "../components/RowDetailDrawer";

// 第十八批 DR 段第 622 条 622-R5（规矩 36「事先知道必被拒的先变灰」、规矩 19；JDR-10、JDR-12）：草案按后端给的生效时机写明何时生效。
// 是否已过由后端按该草案范围的当前营业日判（ENUM:187），与批准时的 409 是同一判断，前端不按日历算。
export type EffectiveTiming = "passed" | "today" | "future";

export const PASSED_RESUBMIT = "生效起始日期已过，须起草人改期后重新提交";
export const PASSED_VOID = "生效起始日期已过，批准后不生效，须重报";

/** approvalVoids：批准时已过不报错、草案下线不生效的类（高价值判定阈值）写「须重报」。 */
export function effectiveTimingText(timing: string | null | undefined, effectiveFrom: string | null | undefined, approvalVoids = false): string {
  if (timing === "passed") return approvalVoids ? PASSED_VOID : PASSED_RESUBMIT;
  if (timing === "today") return "生效日为今天，批准即生效";
  if (timing === "future") return `批准后待生效，${cnDate(effectiveFrom)}起生效`;
  return "";
}

/**
 * 622-R6（2026-12-15 18DR 控制席判定第 1、2 点；规矩 19、36）：审批处（审批链页、待复核清单）的高价值阈值、分红待审单——已过的各审批节点都写「生效起始日期已过，
 * 批准后不生效，须重报」（批准不被拒，草案下线或记过期）；今天、以后只在当前节点是最高权限节点时写（上级批了并不生效）。
 */
export function reviewTimingText(timing: string | null | undefined, effectiveFrom: string | null | undefined, masterNodeCurrent: boolean): string {
  return timing === "passed" || masterNodeCurrent ? effectiveTimingText(timing, effectiveFrom, true) : "";
}
