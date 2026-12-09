-- 文件版本：V0.01
-- V857：第十八批 DK 段第 612 条 612-R4（PGM:682「外部审计/监管只能查看划定的范围与时间段」；第十八批裁决 77「各清单、明细、导出只看得到这段时间发生的记录」）：
--   主管复核单的发起时刻。evaluated_at 建单时是发起时刻，审批办结（批准、驳回、作废、撤回）时被改写成办结时刻；外审数据时段对复核单原件、审批链与
--   待复核清单按发起时刻判，故另加一列，建单时写入，之后任何更新都不改。
--   默认值 now()：生产只有 JdbcPlatformRepository.saveSupervisorReview 一处建单，显式写当次 evaluated_at、ON CONFLICT 更新不碰它；测试夹具另有多处
--   直接 INSERT 不经该处，默认值让它们照旧可写。研发阶段无存量（UD-07），既有行取 evaluated_at 只为满足 NOT NULL。
ALTER TABLE supervisor_review_decisions ADD COLUMN initiated_at TIMESTAMPTZ NOT NULL DEFAULT now();
UPDATE supervisor_review_decisions SET initiated_at = evaluated_at;

COMMENT ON COLUMN supervisor_review_decisions.initiated_at IS '发起时刻：复核单建立时写入，审批办结（批准、驳回、作废、撤回）后不变；外审数据时段按此判复核单原件、审批链与待复核清单';
