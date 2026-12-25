-- 文件版本：V0.01
-- 第 1110 条：分红计算单明细行类型（现行 V731）加 revenue_dealer（经销货款）。
-- 依据 BSM:1246「经销货款属于销售主体的批发收入……计入销售主体自身收入和分红净利润基数」。
ALTER TABLE dividend_statement_lines DROP CONSTRAINT IF EXISTS chk_dsl_line_type;
ALTER TABLE dividend_statement_lines ADD CONSTRAINT chk_dsl_line_type CHECK (line_type IN
    ('revenue_bar', 'revenue_bar_refund', 'revenue_ticket', 'revenue_ticket_refund', 'revenue_amusement', 'revenue_dealer',
     'cost_inventory', 'expense_rent_allocation', 'expense_energy', 'expense_property_fee',
     'expense_labor', 'expense_amortization', 'expense_other', 'expense_ticket_service_fee', 'tax_period',
     'net_profit', 'loss_carryforward', 'legal_cap', 'platform_share', 'principal_gross', 'tax_withheld',
     'principal_net', 'arrears_offset', 'custom_deduction', 'reserve_withheld', 'payout',
     'shareholder_gross', 'shareholder_tax_withheld', 'shareholder_payout', 'rounding_residual', 'loan_repayment'));
