# P1 酒吧账单拆单/合单接口契约 V0.13

## 1. 范围

本切片补齐酒吧 SaaS 增强中的账单级拆单、合单、操作留痕和最小权限闭环。适用于客人要求分开支付、同桌多账单合并结账、前台误操作后需要保留证据的场景。

本期只处理账单金额级拆分和账单级合并，不处理菜品/酒水明细级拆分、已支付账单合并、跨酒吧合并、财务结算后的反向重算和配方成本重算。

## 2. 接口

| 方法 | 路径 | 权限 | 说明 |
| --- | --- | --- | --- |
| POST | `/api/v1/bar/bills/{bill_id}/split` | `bar.bill.split_merge` | 将一张未支付、未结算账单按金额拆出一张子账单 |
| POST | `/api/v1/bar/bills/{bill_id}/merge` | `bar.bill.split_merge` | 将另一张未支付、未结算且同酒吧账单合入主账单 |
| GET | `/api/v1/bar/bills/{bill_id}/operations` | `bar.bill.split_merge` | 查询账单拆单/合单操作记录 |

## 3. 请求

拆单：

```json
{
  "idempotency_key": "split-bill-once",
  "split_amount_cent": 40000,
  "reason": "guest wants separate payment",
  "evidence_attachment_ids": ["att_1"]
}
```

合单：

```json
{
  "idempotency_key": "merge-bill-once",
  "merged_bill_id": "bill_2",
  "reason": "same table checkout together",
  "evidence_attachment_ids": ["att_1"]
}
```

## 4. 业务规则

- 拆单金额必须大于 0 且小于原账单应付金额。
- 已支付、已结算、已合并的账单不得拆单。
- 合单双方必须属于同一酒吧。
- 合单双方必须均为未支付、未结算状态。
- 合单不得将账单合入自身。
- 拆单成功后，原账单应付金额减少，生成子账单；子账单保持未支付、未结算。
- 合单成功后，主账单金额增加，副账单金额清零，并标记为 `merged`。
- 合单后的提成按各桌原账单分别计，归各桌的订台人，用各自订单下单时锁定的费率；自来客那桌不计；对副账单点计提的按最终主账单计提（第十八批 GE 段第 1106 条；BSM:1080）。
- 合单后再拆的，子账单先拿主账单自己那桌扣掉减免和赠品成本以后的部分，不够再按开单先后拿别桌的。之后某桌退的比它在所选账单里剩的多时，差额和还在收这桌的别张账单对调份额，各张应付不变；对方已结清的，提成同一事务重算（第十八批 GE 段第 1106 条；BSM:1071；BSM:1080）。
- 合单后退品形成的低消留款记在退酒那桌自己的原账单上，由那桌下次抵用；整张退款各桌各看自己的最低消费（第十八批 GE 段第 1107 条；BSM:1065）。
- 账单被「作废并冲正」后，再生成账单只开没有账单在收的部分，拆出去还在收的子账单不重复开；服务费只补差额，只剩服务费没收的开一张商品额为 0 的账单。作废了还没重开就退酒的，没有账单在收的部分抵得过这次退的，只撤这件商品，不减别的账单、不退款（第十八批 GE 段第 1108 条；BSM:1077；BSM:1080；PGM:303）。
- 所有拆单/合单必须写入 `bar_bill_operations`，记录操作类型、主账单、副账单/生成账单、金额、原因、操作人、证据附件、快照和幂等键。

## 5. 错误码

| 错误码 | 触发条件 |
| --- | --- |
| `BAR_BILL_NOT_FOUND` | 账单不存在 |
| `BAR_BILL_NOT_SPLITTABLE` | 账单状态不允许拆单 |
| `BAR_BILL_SPLIT_AMOUNT_INVALID` | 拆单金额非法 |
| `BAR_BILL_NOT_MERGEABLE` | 账单状态不允许合单 |
| `BAR_BILL_MERGE_SAME_BILL` | 合单目标为同一账单 |
| `BAR_BILL_MERGE_BAR_MISMATCH` | 主副账单不属于同一酒吧 |

## 6. 审计事件

| 动作 | 成功事件 | 失败事件 |
| --- | --- | --- |
| 拆单 | `bar.bill.split` | `bar.bill.split_failed` |
| 合单 | `bar.bill.merge` | `bar.bill.merge_failed` |

## 7. 验收

- 相同 `idempotency_key` 的拆单/合单重试不会重复生成账单或重复叠加金额。
- 拆单后可查询到原账单、子账单和对应操作记录。
- 合单后可查询到主账单金额变更、副账单 `merged` 状态和对应操作记录。
- 已支付、已结算、已合并、跨酒吧、自合并、金额非法等场景必须返回明确错误码。
- V033 必须创建 `bar_bill_operations`，并写入 `bar.bill.split_merge` 权限，默认授予 `role_platform_admin`。
