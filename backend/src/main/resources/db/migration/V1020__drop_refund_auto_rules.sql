-- 文件版本：V0.01
-- 第 1162 条 1162-R1：删掉退款自动放行规则。依据：用户 2026-08-09 裁决「PRD 严格按 HTML 口径、自造的直接删」点名删第一档「既定规则自动退」；
--   BSM:806「符合明确例外的退款仍按金额和风险执行授权与复核，申请人不得审批自己的申请」。研发阶段无存量（UD-07），不搬数据。
DROP TABLE refund_auto_rules;

UPDATE permissions SET permission_name = '创建更新退款自助限额' WHERE permission_code = 'refund.authority.manage';
UPDATE permissions SET permission_name = '查看退款自助限额' WHERE permission_code = 'refund.authority.view';
