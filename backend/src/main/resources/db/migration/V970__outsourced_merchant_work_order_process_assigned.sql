-- 文件版本：V0.01
-- 第十八批 EP 段第 664 条 664-R1（操作员看-45「允许外包账户看、处理派给自己的商户工单」；PGM:681「外包/服务商人员……只能处理被指派的工单……
-- 开通哪些外包账号、能做什么由管理员分配。」）：外包处理派给自己的商户工单另立一个码。员工的处理码须授出审批，放进外包维保模板会让平台管理员套不了模板。
-- 照 V181、V530：只进外包维保模板 tpl_outsourced_facility，不给外包角色直挂。
INSERT INTO permissions (permission_code, permission_name, domain, risk_level, requires_approval, status)
VALUES ('merchant.service_work_order.process_assigned', '处理派给自己的商户工单', 'merchant_service', 'medium', FALSE, 'active');

INSERT INTO permission_template_items (template_id, permission_code, effect, data_scope, sensitive)
VALUES ('tpl_outsourced_facility', 'merchant.service_work_order.process_assigned', 'grant', 'assignee', FALSE);

INSERT INTO role_permissions (role_id, permission_code)
VALUES ('role_platform_admin', 'merchant.service_work_order.process_assigned');
