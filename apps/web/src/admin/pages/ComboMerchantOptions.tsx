// 文件版本：V0.01
// 第十八批 EN 段第 762 条 762-R1（ENUM:195「选“其他”的商户，必须在商户档案里指定一家主管公司并说明理由，未指定的不得开通任何结算与分账。」；规矩 36）：
//   组合式套票配置的商户下拉，没指定主管公司的「其他」商户置灰并写明先补商户档案（后端绑定同样 409）。
export type ComboMerchant = { id: string; merchantName: string; merchantType: string | null; supervisingCompanyId?: string | null };

export function canJoinTicket(merchant: ComboMerchant): boolean {
  return merchant.merchantType !== "other" || Boolean(merchant.supervisingCompanyId);
}

export function ComboMerchantOptions({ merchants }: { merchants: ComboMerchant[] }) {
  return (<>
    {merchants.map((merchant) => (
      <option key={merchant.id} value={merchant.id} disabled={!canJoinTicket(merchant)}>
        {canJoinTicket(merchant) ? merchant.merchantName : `${merchant.merchantName}（未指定主管公司，先补商户档案）`}
      </option>
    ))}
  </>);
}
