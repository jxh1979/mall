// 文件版本：V0.69
export type AdminUser = {
  id: string;
  username: string;
  accountType: string;
  organizationId?: string | null;
  merchantId?: string | null;
};

export type EffectivePermissions = {
  grants: string[];
  denies: string[];
  wildcard: boolean;
  computedAt?: string;
};

export type EffectivePermissionsState =
  | { status: "loading" }
  | { status: "ready"; value: EffectivePermissions }
  | { status: "error" };

// 导航业务域分组键（frontend-admin §4.3：菜单按业务域聚合，避免 30 项平铺）。
export type AdminNavGroup =
  | "overview"
  | "merchant"
  | "ticketing"
  | "bar"
  | "amusement"
  | "inventory"
  | "finance"
  | "settlement"
  | "vendor"
  | "governance"
  | "integration"
  | "access"
  | "risk"
  | "audit"
  | "compliance"
  | "ops";

/**
 * 账号形态（用户裁决：菜单按形态直接隐藏）：
 * - platform：平台/员工账号（无 merchantId、非外包）；
 * - merchant：商户归属账号（user.merchantId 非空）；
 * - vendor：外包机构账号（accountType=outsourced_vendor）。
 */
export type AdminAccountForm = "platform" | "merchant" | "vendor";

export type AdminRoute = {
  pageId: string;
  label: string;
  route: string;
  module: string;
  /** 导航业务域分组键；缺省时回落到 module 文案展示。 */
  group?: AdminNavGroup;
  requiredPermissions: string[];
  /** 仅这些账号形态可见/可进入；缺省=全部形态。不匹配的账号菜单不渲染，直链显示业务化提示。 */
  accountForms?: AdminAccountForm[];
};

export type AdminApiClient = {
  get<T>(path: string): Promise<T>;
  getPaged<T>(path: string): Promise<{ items: T[]; total: number; page: number; size: number }>;
  post<T>(path: string, body?: Record<string, unknown>): Promise<T>;
  put<T>(path: string, body?: Record<string, unknown>): Promise<T>;
  patch<T>(path: string, body?: Record<string, unknown>): Promise<T>;
  delete<T>(path: string): Promise<T>;
  /** multipart 上传（图片等）：不做 JSON 键转换，浏览器自动设 multipart 边界。可选=既有测试 mock 无需改。 */
  postForm?<T>(path: string, form: FormData): Promise<T>;
  /** 第十八批 DH 段第 395 条 E1-R17：取整份 data（带 items 数组的单个对象不拍平）。可选=既有测试 mock 无需改。 */
  getData?<T>(path: string): Promise<T>;
  postData?<T>(path: string, body?: Record<string, unknown>): Promise<T>;
  /** 第 23 条 23-R3：下载服务端生成的导出文件（带密码 PDF），返回文件与下载文件名。可选=既有测试 mock 无需改。 */
  getFile?(path: string): Promise<DownloadedFile>;
  /** 会话已失效时由外壳退回登录页（见 AdminApi.onSessionExpired）。可选=既有测试 mock 无需改。 */
  onSessionExpired?: (() => void) | null;
};

/** 第 23 条 23-R3 下载到的导出文件。 */
export type DownloadedFile = { blob: Blob; fileName: string };

export type AdminPageProps = {
  api: AdminApiClient;
  user: AdminUser;
  setActionResult: (value: unknown) => void;
  setGlobalError: (value: string | null) => void;
  /**
   * 当前账号的有效权限状态，供页面做按钮级权限门控（useCan / PermissionButton /
   * HighRiskConfirm 的 permissionsState）。AdminApp 注入；缺省视为 loading（fail-safe）。
   */
  effectivePermissions: EffectivePermissionsState;
  /** M002-F49：重新读取当前账号的有效权限并更新 effectivePermissions，返回新值；页面改了本人权限后调用。AdminApp 注入。 */
  refreshEffectivePermissions?: () => Promise<EffectivePermissions>;
  /** 全链下钻：跳到承载某对象的后台页并定位（TraceLink 用）。AdminApp 注入。 */
  navigateTo?: (pageId: string, objectId?: string) => void;
  /** 下钻进入本页时携带的对象 id（URL ?focus=），供本页定位/高亮/过滤。 */
  focusObjectId?: string;
  /**
   * 第 23 条 23-R5：敏感页每次载入完把显示的行交给外壳，登记「这一次看到的是哪些对象」（PGM:687）。行 id 按 objectType 记，
   * 行上的 customerId、merchantId 另记为客人、商户；非敏感页调用不登记。AdminApp 注入。
   */
  reportViewedObjects?: (objectType: string, rows: ReadonlyArray<ViewedRow>) => void;
};

/** 第 23 条 23-R5 敏感页看到的一行（见 AdminPageProps.reportViewedObjects）。 */
export type ViewedRow = { id?: string | null; customerId?: string | null; merchantId?: string | null };

// T12 经营看板：以 metric_code 为权威键的指标 map（与后端 OverviewResponse 对齐）。
// value 可能为 null（数据源未就绪/源表无 merchant_id 维度，不伪造）。
export type MetricValue = {
  value: number | null;
  unit?: string | null;
  note?: string | null;
  dimension?: Record<string, unknown> | null;
};

// 第十八批 EO 段 486-R3：看板响应的综合体。projectId 为空＝全平台合计；projects＝本人可以换着看的综合体，商户口径等没有。
export type DashboardScope = {
  projectId?: string | null;
  projectName?: string | null;
  projects?: Array<{ id: string; name: string }> | null;
};

export type OverviewPayload = DashboardScope & {
  asOf: string;
  scope: string | null;
  businessDate: string;
  metrics: Record<string, MetricValue>;
};

// P2 集团/跨项目汇总（R6-D13）：按 project 维 rollup（当前单综合体即单 project）。
export type GroupProjectRollup = {
  projectId: string;
  projectName: string;
  merchantCount: number;
  metrics: Record<string, MetricValue>;
  belowBenchmarkMetrics?: string[];
};

export type GroupOverviewPayload = {
  asOf: string;
  businessDate: string;
  groupBy?: string;
  groupAverages?: Record<string, MetricValue>;
  projects: GroupProjectRollup[];
};

export type AccessUserRow = {
  merchantOwnerSource?: "profile" | "dividend_plan" | null;
  id: string;
  username: string;
  /** 员工档案里的姓名；没有档案或没有姓名的账号不带。 */
  staffName?: string | null;
  accountType: string;
  status?: string;
  phone?: string | null;
  phoneHash?: string | null;
  organizationId?: string | null;
  merchantId?: string | null;
  createdVia?: string | null;
  consentReference?: string | null;
  evidenceAttachmentIds?: string[];
  operatorNote?: string | null;
};

/** 第十八批 BX 段第 372 条：外审数据时段一行（起止两端都含）；externalAudit＝该账号当前带外审标记（684-R1）。 */
export type AuditDataWindowRow = { userId: string; dataFrom: string; dataTo: string; externalAudit: boolean };

export type PermissionDefinitionRow = {
  permissionCode?: string;
  code?: string;
  permissionName?: string;
  name?: string;
  domain?: string;
  riskLevel?: string;
  requiresApproval?: boolean;
  status?: string;
};

export type PermissionTemplateRow = {
  id: string;
  templateCode?: string;
  templateName?: string;
  name?: string;
  description?: string | null;
  templateType?: string;
  sourceTemplateId?: string | null;
  status?: string;
  validFrom?: string | null;
  validUntil?: string | null;
  singleUse?: boolean;
  permissionCodes?: string[];
  permissions?: string[];
};



export type TicketOrderRow = {
  id: string;
  orderNo?: string;
  ticketTypeId?: string;
  quantity?: number;
  visitDate?: string;
  salesChannel?: string;
  amountCent?: number;
  baseAmountCent?: number;
  dynamicAdjustmentCent?: number;
  dynamicPricingRuleId?: string;
  payStatus?: string;
  issueStatus?: string;
  status?: string;
  closeReason?: string | null;
  createdAt?: string;
  paidAt?: string;
};

export type TicketRefundRow = {
  id: string;
  targetId?: string;
  refundAmountCent?: number;
  reason?: string;
  refundChannel?: string;
  status?: string;
  requestedBy?: string;
  approvedBy?: string;
  approvedAt?: string;
  createdAt?: string;
  merchantId?: string;
  // TK-05（BSM:804/806）：退款理由类别（五种情形 / 最高权限逐笔放行 / 通票安全例外）与责任主体。
  reasonCode?: string;
  responsibleEntityId?: string;
  // ROOT-03-R20（BSM 第 1749 行）：批准时分到在线笔、待财务原路打款的各笔；储值部分已当场回卡，不在其中。未分笔为空。
  payoutItems?: { channel: string; amountCent: number }[] | null;
};

// TK-05 通票安全事件（BSM:804 通票安全例外）：outcome=refund 退该人份票款，restore 恢复本次 1 次完整补偿使用机会。
export type TicketSafetyEventRow = {
  id: string;
  orderId?: string;
  parentTicketId?: string;
  slotIndex?: number;
  reason?: string;
  situation?: string;
  responsibleEntityId?: string;
  outcome?: string;
  status?: string;
  requestedBy?: string;
  requestedAt?: string;
  approvedBy?: string;
  approverBasis?: string;
  refundId?: string;
  compensationBatchId?: string;
  closedBy?: string;
  closedAt?: string;
  closeReason?: string;
};

export type TicketIssuedEntitlementRow = {
  id: string;
  entitlementCode?: string;
  entitlementType?: string;
  totalTimes?: number;
  usedTimes?: number;
  valueAmount?: number;
  status?: string;
  createdAt?: string;
};

export type TicketVerificationRow = {
  id: string;
  verificationNo?: string;
  status?: string;
  source?: string;
  createdAt?: string;
  resultReason?: string;
  // TK-14：status=anomaly 的异常复核记录指向的原成功核销；处置（restored / voided_reversed）、处置人、时间、原因，待处置时为空。
  anomalyOfVerificationId?: string;
  anomalyResolution?: string;
  anomalyResolvedBy?: string;
  anomalyResolvedAt?: string;
  anomalyResolutionReason?: string;
};

export type TicketDynamicPricingRuleRow = {
  id: string;
  ticketTypeId?: string;
  ruleName?: string;
  priority?: number;
  effectiveFrom?: string;
  effectiveTo?: string;
  salesChannel?: string;
  adjustmentType?: string;
  adjustmentRate?: number;
  adjustmentAmountCent?: number;
  minPriceCent?: number;
  maxPriceCent?: number;
  status?: string;
  conditionRule?: TicketDynamicPricingConditionRule | null;
};

// 第十八批 BP 段第 359 条（BSM:782「动态价按时段、容量等规则配置」；第十八批裁决 75）：动态价条件——每日时段（时:分，结束早于开始即跨零点）与
//   到访当天已售满多少张起；键同后端 condition_rule（经客户端转驼峰）。
export type TicketDynamicPricingConditionRule = { timeFrom?: string; timeTo?: string; daySoldMin?: number };

export type TicketDynamicPricingSimulationResult = {
  ticketTypeId?: string;
  visitDate?: string;
  salesChannel?: string;
  basePriceCent?: number;
  adjustmentCent?: number;
  finalPriceCent?: number;
  matchedRuleId?: string;
  explanation?: string;
};

export type BarTableRow = {
  id: string;
  tableCode?: string;
  tableName?: string;
  capacity?: number;
  guestLimit?: number;
  barId?: string;
  // ROOT-03-R7：card_seat / vip / bar_counter / loose_table（散台，扫码点单）。
  tableType?: string;
  status?: string;
  // 第十批 TK-27-R2（BSM L1058 待清台超时提醒）：待清台起始时刻与是否已超过酒吧配置的提醒时限。
  pendingClearSince?: string | null;
  pendingClearOverdue?: boolean;
  // ROOT-03-R19（ENUM 第 100 行排他预留）：正占着该台位的订台号（已预留）；没有为空。
  heldReservationId?: string | null;
  /** 第十八批 EI 段 739-R4（BSM:1065）：最低消费（分），0＝没有最低消费。 */
  minConsumptionCent?: number;
};

export type BarReservationRow = {
  id: string;
  barId?: string;
  tableId?: string;
  customerId?: string;
  guestCount?: number;
  depositStatus?: string;
  status?: string;
  reservedAt?: string;
  createdAt?: string;
  salesStaffId?: string;
  // 第十八批 N 段第 120 条 120-R3（BSM:987「……人数和订台备注……」）：订台备注。
  remark?: string;
  // 第十八批 R 段 152-R4（裁决 34「销售可以通过微信等发送邀请函」）：签发后的邀请函令牌、防伪签名、可进人数与状态（none/active/revoked）。
  invitationToken?: string | null;
  invitationSignature?: string | null;
  invitationCapacity?: number | null;
  invitationStatus?: string | null;
  // 第十八批 AU 段第 265 条 265-R2（BSM:577）：存档时点（空＝未存档）与删除审批状态（none/pending）。
  archivedAt?: string | null;
  deleteStatus?: string;
  // 第十八批 EI 段第 740 条 740-R2、R3（BSM:1063）：占台状态（held/released，空＝没占过）、到店时刻与超时释放的单独原因。
  holdStatus?: string | null;
  arrivedAt?: string | null;
  holdReleaseReason?: string | null;
};

/** 第十八批 C 段第 15 条：员工代订权限停用记录（GET /api/v1/bar/staff-booking-suspensions）。 */
export type BarStaffBookingSuspensionRow = {
  id: string;
  merchantId?: string;
  staffUserId?: string;
  status?: string;
  statMonth?: string;
  noShowCount?: number;
  bookingCount?: number;
  limitPct?: number;
  suspendedAt?: string;
};

export type BarTableSessionRow = {
  id: string;
  barId?: string;
  merchantId?: string;
  businessDate?: string;
  tableId?: string;
  reservationId?: string;
  customerId?: string;
  guestCount?: number;
  status?: string;
  salesStaffId?: string;
  serviceStaffId?: string;
  // 第十八批 K 段 95-R1（BSM:1021）：客人来源 platform_own／marketing／walk_in／channel_reflow。
  guestSource?: string;
  openedAt?: string;
  closedAt?: string | null;
  sessionVersion?: number;
  /** 第十八批 EI 段 739-R1：随本次开台提交的首单编号，只在开台响应里有。 */
  firstOrderId?: string | null;
};


export type BarBillRow = {
  id?: string;
  billNo?: string;
  status?: string;
  paidAmount?: number;
  totalAmount?: number;
  paidAt?: string;
  // 后端 BarBillSummary（G/V349）：开单时按员工岗位快照的提成角色档 + 提成台账真实落库费率/金额。
  // 页面显示提成比例一律读 commissionRateBp，不写死 15%/10%（配置中心改费率后页面须跟着变，否则对账对不上）。
  salesRoleType?: "sales" | "non_sales";
  commissionRateBp?: number | null;
  commissionAmountCent?: number | null;
  // 第十八批 AU 段第 282 条 282-R1：账单应付、已付、小费金额（分）；第 283 条 283-R1：未结账单的低消差额（分，0＝已达标；已并单、作废为空）；
  // 第十八批 AY 段第 342 条 342-R1：已结账单仅在所在开台会话仍开台且有差额时带差额，否则为空。
  payableAmountCent?: number;
  paidAmountCent?: number;
  tipAmountCent?: number;
  minSpendGapCent?: number | null;
};

export type BarOrderRow = {
  id: string;
  // 第十八批 AU 段第 282 条 282-R2：后端 BarOrderView.bar_id，合单下拉只列同一酒吧的账单。
  barId?: string;
  tableId?: string;
  // 后端 BarOrderRecord.sales_staff_id（adminClient 已 snake->camel）= 这单的销售归属人（员工 user_id）。
  // 注意：有归属人 ≠ 按销售人员费率计提——费率档看的是该员工在员工档案里有没有「销售岗」标识（G/V349），
  // 拆分统计一律读 bills[0].salesRoleType，不要拿本字段的有无当销售档判据（旧口径正是这么错的）。
  salesStaffId?: string;
  status?: string;
  /** 列表接口实际返回字段（BarOrderRecord.totalAmountCent，分）；totalAmount 为旧字段兼容保留。 */
  totalAmountCent?: number;
  totalAmount?: number;
  createdAt?: string;
  paidAt?: string;
  // 后端 BarOrderView.bills（每单最新在前）：账单号+支付状态，供账单列/结算/提成定位账单；修复前后端从不返回。
  bills?: BarBillRow[];
  // 第十批 TK-26-R2（BSM L1025「分别标注已上菜与未上菜」）：后端 BarOrderView.items，后台按明细勾选送达。
  items?: BarOrderItemRow[];
  // 第十八批 T 段第 157 条 157-R2：后端 BarOrderView 台位类型（vip＝包厢，只有包厢能挂起）与本单挂起状态、挂起金额（分）。
  tableType?: string;
  suspensionStatus?: string;
  suspensionAmountCent?: number;
  // 第十八批 T 段第 157 条 157-R3：本单挂起记录全文（转坏账后带未收售价、库存成本与赔偿登记，责任人为空＝门店损耗）。
  suspension?: {
    id: string;
    status: string;
    badDebtReason?: string;
    // 157-R4：高价值转坏账待复核的库存高价值复核单（批准后保留，驳回清空）。
    badDebtReviewId?: string;
    badDebtConfirmedAt?: string;
    unpaidPriceCent?: number;
    inventoryCostCent?: number;
    compensationLines?: { orderItemId: string; responsibleUserId?: string | null; costCent: number }[];
    writtenOffAt?: string;
    // 157-R6：取消申请所列明细与原因、经理审批时间（批准后等高价值退品审批时仍为取消审批中）。
    cancelItemIds?: string[];
    cancelReason?: string;
    cancelDecidedAt?: string;
  };
  // 第十八批 T 段第 157 条 157-R5 ⑥：本单关台未付清待办的升级时间（未升级为空）；已升级的转坏账按钮对能进本页的用户放开，由后端按排班鉴权。
  unpaidCloseEscalatedAt?: string;
};

/** 酒吧订单明细（后端 BarOrderItemRecord）：deliveryStatus pending=未上菜 / delivered=已上菜 / voided=已撤单。 */
export type BarOrderItemRow = {
  id: string;
  productName?: string;
  quantity?: number;
  amountCent?: number;
  deliveryStatus?: string;
};

/**
 * V345（BAR-VOID-A1）退菜退酒申请流水（后端 BarOrderItemVoidRecord）。
 * approvalMode=approval_first 表示「先审后行」：审批通过前账单与库存一律未动（effectsAppliedAt 为空）；
 * immediate 表示低价值/出品前撤单的即时生效路径，审批为事后抽检、驳回才对称冲销。
 */
export type BarOrderItemVoidRow = {
  id: string;
  orderId?: string;
  orderItemId?: string;
  voidType?: string;
  quantity?: number;
  amountCent?: number;
  wasDelivered?: boolean;
  returnToStock?: boolean;
  reason?: string;
  status?: string;
  evidenceAttachmentIds?: string[];
  createdAt?: string;
  reviewedByUserId?: string;
  reviewedAt?: string;
  reviewReason?: string;
  approvalMode?: string;
  reasonCode?: string;
  highValueThresholdCent?: number;
  effectsAppliedAt?: string;
};

export type BarProductRow = {
  id: string;
  barId?: string;
  productName?: string;
  productType?: string;
  priceCent?: number;
  currency?: string;
  status?: string;
  soldOut?: boolean;
  /** 第十八批 AK 段第 221 条（ENUM:111 沽清两档）：temporary 临时沽清 / long_term 长期下架，在售为空；临时沽清另带到期时间（本营业日结束时刻）。 */
  soldOutType?: string | null;
  soldOutUntil?: string | null;
  /** V152 内部结算价（分）：平台↔酒吧成本结算价基；null/未录入=不参与结算/提成扣减。 */
  internalSettlementPriceCent?: number | null;
  /** V256 图形化点单 POS：分类 FK（null=未分类）+ 商品图片相对路径。 */
  categoryId?: string | null;
  imageUrl?: string | null;
  /** V262 存档/删除范式：archivedAt 非空=已存档；deleteStatus none|pending|approved。 */
  archivedAt?: string | null;
  deleteStatus?: string;
  /** 第十八批 K 段 97-R2（BSM:1065「按杯按标准出酒量扣库存」）：所挂库存商品规格与库位、是否扣库存、按杯的标准出酒量（毫升）。 */
  inventoryItemId?: string | null;
  stockLocationId?: string | null;
  stockDeductionRequired?: boolean;
  standardPourVolume?: number | null;
};

/** V256 酒吧商品分类（图形化点单 POS 阶段1）。 */
export type BarProductCategoryRow = {
  id: string;
  barId?: string;
  categoryName?: string;
  sortOrder?: number;
  status?: string;
  /** V262 存档/删除范式：archivedAt 非空=已存档；deleteStatus none|pending|approved。 */
  archivedAt?: string | null;
  deleteStatus?: string;
};

/** V257 酒吧套餐 + 明细。 */
export type BarComboItemRow = {
  id: string;
  productId: string;
  productName?: string;
  quantity: number;
};
export type BarComboRow = {
  id: string;
  barId?: string;
  comboName?: string;
  priceCent?: number;
  internalSettlementPriceCent?: number | null;
  imageUrl?: string | null;
  status?: string;
  items?: BarComboItemRow[];
  /** V262 存档/删除范式：archivedAt 非空=已存档；deleteStatus none|pending|approved。 */
  archivedAt?: string | null;
  deleteStatus?: string;
};

export type StoredWineRow = {
  id: string;
  savedNo?: string;
  /** 所属酒吧（登记时的 bar_id，即该酒吧商户 id；SavedBottleRecord.barProjectId）。 */
  barProjectId?: string;
  customerId?: string;
  customerName?: string;
  itemId?: string;
  itemName?: string;
  /** 列表接口实际返回字段（SavedBottleRecord.remainingQuantity）；quantity 为旧字段兼容保留。 */
  remainingQuantity?: number;
  quantity?: number;
  status?: string;
  createdAt?: string;
  expireAt?: string;
  /** FS-017：门店退出交平台后的保管主体/指定领取地点/交接时间；补存瓶回指原作废瓶。 */
  custodianEntityId?: string;
  pickupLocation?: string;
  handedOverAt?: string;
  remedyOfSavedBottleId?: string;
};

/** FS-017 存酒补存/赔付记录（GET /saved-bottles/{id}/remedies；对客交付状态与内部追收状态分别记录）。 */
export type StoredWineRemedyRow = {
  id: string;
  savedBottleId?: string;
  remedyType?: string;
  amountCent?: number;
  lossCostCent?: number;
  bearerType?: string;
  bearerId?: string;
  customerDeliveryStatus?: string;
  deliveredAt?: string;
  recoveryPartyType?: string;
  recoveryPartyId?: string;
  recoveryAmountCent?: number;
  recoveryStatus?: string;
  advanceApprovedAt?: string;
  createdAt?: string;
};

export type ContractRow = {
  id: string;
  admissionStep?: string;
  merchantId?: string;
  contractSubjectId?: string;
  operationSubjectId?: string;
  settlementSubjectId?: string;
  effectiveDate?: string;
  expiryDate?: string;
  rentTerms?: Record<string, unknown>;
  shareholderRatioForReport?: number;
  attachmentIds?: string[];
  evidenceAttachmentIds?: string[];
  lifecycleStatus?: string;
  status?: string;
  reviewId?: string | null;
  createdAt?: string;
  updatedAt?: string;
};

export type SupervisorReviewPolicyRow = {
  id: string;
  policyCode?: string;
  actionType?: string;
  minAmountCent?: number;
  requiredLevel?: number;
  blocksByDefault?: boolean;
  requiredEvidenceTypes?: string[];
  status?: string;
};


export type AmusementProjectRow = {
  id: string;
  projectCode?: string;
  projectName?: string;
  capacity?: number | string;
  openStatus?: string;
  /** 第十八批 BR 段 357-R1：游乐公司为该项目引用的所属商户内部结算价目录条目；空＝不参与域内结算。 */
  catalogItemCode?: string | null;
  /** 第十八批 DA 段 435-R1：项目所属游乐商户（18CC 起列表与新建返回带该字段）。 */
  merchantId?: string | null;
};

/** 游乐项目↔权益类型绑定（V341 软删范式：存档轴 + 删除轴，delete_status='approved' 为墓碑）。 */
export type AmusementProjectEntitlementRow = {
  id: string;
  projectId?: string;
  entitlementType: string;
  createdAt?: string;
  archivedAt?: string | null;
  archivedBy?: string | null;
  archiveReason?: string | null;
  deleteStatus?: string | null;
  deleteRequestedBy?: string | null;
  deleteRequestedAt?: string | null;
  deleteReason?: string | null;
};

export type AmusementSessionRow = {
  id: string;
  projectId?: string;
  sessionName?: string;
  startsAt?: string;
  endsAt?: string;
  startTime?: string;
  endTime?: string;
  capacity?: number | string;
  usedCapacity?: number | string;
  lockedCapacity?: number | string;
  status?: string;
};

// V232 补时间第2批：游乐核销记录（核销时间 createdAt + 对应场次 sessionId + 核销结果）。
export type AmusementVerificationRow = {
  id: string;
  projectId?: string;
  sessionId?: string;
  deviceId?: string;
  staffId?: string;
  verificationResult?: string;
  verifiedPeople?: number | string;
  createdAt?: string;
  // 阶段3：出场/释放语义 + 关联通票号（LEFT JOIN ticket_verifications.verification_no）。
  direction?: string;
  releasedAt?: string;
  entryVerificationId?: string;
  entitlementId?: string;
  locationPointId?: string;
  linkedTicketNo?: string;
  // 第十八批 DA 段第 435 条：核销所属项目的名称（项目改正所属商户后原商户查不到该项目，页面按它写项目名）。
  projectName?: string;
};

// 阶段3：并发在场容量快照（在场容量看板）。
export type AmusementCapacitySnapshotRow = {
  id: string;
  projectId?: string;
  sessionId?: string;
  locationPointId?: string;
  deviceId?: string;
  dimension?: string;
  capacityLimit?: number | string;
  occupiedCount?: number | string;
  updatedAt?: string;
};

export type AmusementGroupBookingRow = {
  id: string;
  projectId?: string;
  sessionId?: string;
  bookingType?: string;
  customerName?: string;
  partySize?: number | string;
  reservedCapacity?: number | string;
  bookingStatus?: string;
  evidenceAttachmentIds?: string[];
  createdAt?: string;
  updatedAt?: string;
  paidAt?: string;
};

export type AmusementSafetyInspectionRow = {
  id: string;
  inspectionNo?: string;
  projectId?: string;
  projectName?: string;
  templateId?: string;
  items?: Array<Record<string, unknown>>;
  overallResult?: string;
  riskLevel?: string;
  inspectionStatus?: string;
  rectificationStatus?: string;
  reopenStatus?: string;
  status?: string;
  inspectedAt?: string;
  submittedAt?: string | null;
  recheckedAt?: string | null;
  approvedAt?: string | null;
  operatorNote?: string | null;
  evidenceAttachmentIds?: string[];
  attachmentIds?: string[];
  createdAt?: string;
  updatedAt?: string;
};

export type InventoryItemRow = {
  id: string;
  itemCode?: string;
  itemName?: string;
  category?: string;
  unit?: string;
  status?: string;
  minQuantity?: number;
  // 第十八批第 24 条：库房主管手工标记的高价值（标记与取消须填理由留痕）。
  manualHighValue?: boolean;
  /** 第十八批 I 段第 76 条：规格容量（毫升），按杯按容量扣库存的物料登记；不按容量扣的为空。 */
  specVolumeMl?: number | null;
};

export type StockBalanceRow = {
  id: string;
  itemId?: string;
  locationId?: string;
  /** 库位名称：库位就是库房（按整库记）时为库房名称，子库位为空。 */
  locationName?: string | null;
  locationType?: string;
  quantity?: number;
  /** 可用数（总数减预占）；后端扣减按它判。 */
  availableQuantity?: number;
  /** 第十八批 I 段第 76 条：已开瓶余量（毫升）；已开瓶的酒不计入瓶数。 */
  openedVolumeMl?: number;
  status?: string;
};

export type StockMovementRow = {
  id?: string;
  itemId?: string;
  quantity?: number;
  movementType?: string;
  businessType?: string;
  status?: string;
  createdAt?: string;
  /** V296 成本台账（移动加权，整数分）；null=无成本基准（存量未录进货价，不编造）。 */
  unitCostCent?: number | null;
  totalCostCent?: number | null;
  /** 第十八批 I 段第 76 条：按杯出品、退品与驳回的出酒量与损耗量（毫升）；按瓶为空。第 570、572 条：按毫升报损与更正冲回的毫升也在这一列。 */
  volumeMl?: number | null;
  lossVolumeMl?: number | null;
};

export type FinanceLedgerRow = {
  id: string;
  /** 后端 ar-ap-items 真实凭证号字段（item_no → itemNo）。 */
  itemNo?: string;
  billNo?: string;
  sourceDoc?: string;
  sourceId?: string;
  counterpartyId?: string;
  sourceType?: string; // ar_ap 来源类型（含退租相关 termination_penalty/deposit_refund）
  /** 第十八批 DH 段第 395 条 E1-R17（追-64）：款项中文名（追溯补付、追收、冲回行有）。 */
  displayLabel?: string | null;
  counterparty?: string;
  direction?: string;
  /** 单位：分（amount_cent / paid_amount_cent / unpaid_amount_cent）。 */
  amountCent?: number;
  paidAmountCent?: number;
  unpaidAmountCent?: number;
  dueDate?: string;
  totalAmount?: number;
  amount?: number;
  paidAmount?: number;
  status?: string;
};


// 第十八批 Y 段第 180 条 180-R2：对账批次与差异按后端财务记录字段（ReconciliationBatchRecord、ReconciliationDifferenceRecord）。
export type ReconciliationBatchRow = {
  id: string;
  batchNo?: string;
  scopeType?: string;
  scopeId?: string;
  businessDate?: string;
};

export type ReconciliationDifferenceRow = {
  id: string;
  batchId?: string;
  differenceType?: string;
  businessRef?: string;
  amountCent?: number;
  expectedAmountCent?: number | null;
  actualAmountCent?: number | null;
  source?: string;
  status?: string;
  evidenceAttachmentIds?: string[];
  // 第十八批 Y 段第 181 条 181-R1：负责人、进入本阶段的时刻、识别写下的差异原因、待复核时的复核单号。
  responsibleUserId?: string | null;
  stageEnteredAt?: string | null;
  identifiedCause?: string | null;
  reviewId?: string | null;
  // 第十八批 Y 段第 181 条 181-R2：本阶段（待识别或待处理）已超时升级的时刻，未升级为空。
  stageEscalatedAt?: string | null;
  // 第十八批 AL 段第 223 条 223-R1：提交复核时是否认定结果入应收应付台账；复核通过后入账的台账编号，未入账为空。
  ledgerEntry?: boolean;
  postedArApItemId?: string | null;
  // 第 1121 条：请哪个渠道说明、什么时候请、什么时候到期、渠道怎么说（没请过、没说明为空），以及处理结论。
  explanationChannel?: string | null;
  explanationRequestedAt?: string | null;
  explanationDueAt?: string | null;
  channelExplanation?: string | null;
  closeReason?: string | null;
};

export type MerchantWorkOrderRow = {
  id: string;
  merchantId?: string;
  spaceId?: string;
  contractId?: string;
  workOrderType?: string;
  priority?: string;
  status?: string;
  title?: string;
  description?: string;
  reportedByUserId?: string;
  reportedChannel?: string;
  ownerDepartment?: string;
  ownerUserId?: string;
  dueAt?: string;
  closedAt?: string | null;
  resolution?: string | null;
  satisfactionScore?: number | null;
  evidenceAttachmentIds?: string[];
  createdAt?: string;
  updatedAt?: string;
  // 第十八批 BY 段 383-R4：存档与删除审批状态（含已存档列表）。
  archivedAt?: string | null;
  deleteStatus?: string;
};

export type ProviderAdapterRow = {
  id: string;
  providerCode?: string;
  adapterType?: string;
  mode?: string;
  credentialSecretRef?: string;
  credentialRef?: string;
  status?: string;
  productionReady?: boolean;
};

export type CapabilitySwitchRow = {
  id: string;
  terminalType: string;
  capabilityCode: string;
  scopeType: string;
  scopeId: string;
  enabled: boolean;
  reason?: string | null;
};

export type IntegrationEventRow = {
  id?: string;
  taskNo?: string;
  orderNo?: string;
  verificationNo?: string;
  providerCode?: string;
  channelCode?: string;
  eventType?: string;
  syncType?: string;
  verificationType?: string;
  status?: string;
  retryCount?: number;
  rawPayloadHash?: string;
  errorCode?: string;
  occurredAt?: string;
  createdAt?: string;
  updatedAt?: string;
};

export type RiskAlertRow = {
  id: string;
  ruleId?: string;
  alertType?: string;
  riskLevel?: string;
  objectType?: string;
  objectId?: string;
  summary?: string;
  ownerUserId?: string;
  status?: string;
  evidenceAttachmentIds?: string[];
  createdAt?: string;
  updatedAt?: string;
  resolvedAt?: string | null;
};

export type AuditEventRow = {
  id?: string;
  eventType?: string;
  event_type?: string;
  eventCategory?: string;
  event_category?: string;
  result?: string;
  riskLevel?: string;
  risk_level?: string;
  sourceType?: string;
  source_type?: string;
  summary?: string;
  traceId?: string;
  trace_id?: string;
  requestId?: string;
  request_id?: string;
  objectType?: string;
  object_type?: string;
  objectId?: string;
  object_id?: string;
  targetType?: string;
  target_type?: string;
  targetId?: string;
  target_id?: string;
  beforeAfter?: Record<string, unknown>;
  before_after?: Record<string, unknown>;
  payload?: Record<string, unknown>;
  occurredAt?: string;
  occurred_at?: string;
  receivedAt?: string;
  received_at?: string;
};

export type BusinessMetricSnapshotRow = {
  snapshotId?: string;
  metricKey?: string;
  domain?: string;
  periodType?: string;
  businessDate?: string;
  segmentType?: string;
  segmentId?: string | null;
  segmentName?: string | null;
  actualValue?: number | string;
  baselineValue?: number | string;
  varianceRate?: number | string;
  trendDirection?: string;
  projectionMethod?: string;
  projectedValue?: number | string;
  confidenceScore?: number | string;
  payload?: Record<string, unknown>;
  createdAt?: string;
};

export type BusinessReviewLockRow = {
  id?: string;
  projectId?: string | null;
  domain?: string;
  operatorNote?: string;
  metricCount?: number;
  lockedBy?: string | null;
  lockedAt?: string;
  idempotencyKey?: string;
};

export type MetricDefinitionRow = {
  metricKey: string;
  name?: string;
  domain?: string;
  unit?: string;
  calculationNote?: string;
  ownerRole?: string;
  status?: string;
  createdAt?: string;
  updatedAt?: string;
};

export type MetricAnomalyRow = {
  id: string;
  metricKey?: string;
  domain?: string;
  riskLevel?: string;
  observedValue?: number | string;
  expectedValue?: number | string;
  summary?: string;
  status?: string;
  detectedAt?: string;
  resolvedAt?: string | null;
  dispositionNote?: string | null;
  disposedBy?: string | null;
  disposedAt?: string | null;
  escalatedAlertId?: string | null;
};

// 异常处置历史时间线条目(append-only,来自 audit_events 的 disposition_recorded 事件)。
// who=authContext/actorId、when=occurredAt、from->to/说明/生成的告警号在 metadata 内。
export type AnomalyDispositionEventRow = {
  id?: string;
  occurredAt?: string;
  actorId?: string | null;
  authContext?: string | null;
  eventName?: string;
  // adminClient 深度 snake->camel:后端 metadata 键 from_status/to_status/escalated_alert_id 到前端已转驼峰。
  metadata?: {
    action?: string;
    fromStatus?: string;
    toStatus?: string;
    note?: string;
    escalatedAlertId?: string;
  } | null;
};

export type MerchantScopeWorkOrderRow = {
  id: string;
  merchantId?: string;
  workOrderType?: string;
  priority?: string;
  status?: string;
  title?: string;
  authorizedScope?: string;
  auditEvidenceRef?: string;
  createdAt?: string;
  updatedAt?: string;
};

export type MerchantZoneBillLineRow = {
  id: string;
  feeType?: string;
  description?: string;
  amountCent?: number;
  currency?: string;
};

// 18E 第 21 条（BSM:1323）：商户专区费用总表与当期（计费自然月）综合账单；amountCent 为空＝该名目没有出账路径（本期未出账）。
export type MerchantFeeStatement = {
  contractPlans?: { contractId: string; period: string; feeName: string; amountCent: number; billed: boolean }[];
  entries?: { id: string; feeName: string; amountCent: number; issued: boolean; statementDate?: string | null; objectionDeadline?: string | null; dueDate?: string | null }[];
  month?: string;
  merchantId?: string;
  merchantName?: string;
  feeItems?: { feeName: string; billingBasis?: string | null; bearer?: string | null; amountCent?: number | null }[];
  bill?: {
    lines?: { feeName: string; amountCent: number; paidAmountCent: number; unpaidAmountCent: number }[];
    totalAmountCent?: number;
    paidAmountCent?: number;
    unpaidAmountCent?: number;
  };
};

// 第 92 条（BSM:1597）：商户专区首页未读账单提醒；没持对应查看码的那组为空。
export type MerchantUnreadBills = {
  billMonths?: { month: string; unreadCount: number }[] | null;
  ticketSettlementUnreadCount?: number | null;
  ticketSettlementUnreadMonth?: string | null;
  dividendStatements?: { id: string; periodLabel: string; kind?: string }[] | null;
};

export type MerchantZoneBillRow = {
  id: string;
  merchantId?: string;
  billNo?: string;
  billPeriodStart?: string;
  billPeriodEnd?: string;
  dueDate?: string;
  totalAmountCent?: number;
  currency?: string;
  status?: string;
  agingDays?: number;
  sourceType?: string;
  sourceId?: string;
  lines?: MerchantZoneBillLineRow[];
  createdAt?: string;
  updatedAt?: string;
};

export type MerchantZoneFeeRecipientRow = {
  id: string;
  merchantId?: string;
  feeEvent?: string;
  recipientName?: string;
  recipientPhone?: string;
  status?: string;
  createdAt?: string;
  updatedAt?: string;
};

// F-OPS-08 物业费单价的一版（项目级，第 1136 条起按版本留存；effectiveFrom 空＝自始有效）。
export type PropertyFeeRateRow = {
  id: string;
  projectId?: string;
  ratePerSquareMeterCent?: number;
  minRatePerSquareMeterCent?: number | null;
  maxRatePerSquareMeterCent?: number | null;
  effectiveFrom?: string | null;
  status?: string;
  isDraft?: boolean;
  updatedBy?: string | null;
  updatedByName?: string | null;
  createdAt?: string;
  updatedAt?: string;
};

// F-OPS-08 物业费逐户计费留痕（不退不补；本次生成返回值）。
// 第 1115、1116 条：物业费按天、按段算；名单上的分段没有金额，已出过的取自账单。
export type PropertyFeeSegmentRow = { contractId?: string; from?: string; to?: string; days?: number; areaSquareMeter?: number | string; amountCent?: number };
export type PropertyFeeAreaRow = { merchantId: string; merchantName?: string; billed?: boolean; billable?: boolean; reason?: string | null; segments?: PropertyFeeSegmentRow[] };

export type PropertyFeeBillRow = {
  id: string;
  projectId?: string;
  period?: string;
  merchantId?: string;
  areaSquareMeter?: number | string;
  ratePerSquareMeterCent?: number;
  amountCent?: number;
  segments?: PropertyFeeSegmentRow[];
  arApItemId?: string;
  createdAt?: string;
};

export type MerchantExpenseEntryRow = {
  id: string;
  merchantId?: string;
  period?: string;
  expenseType?: string;
  amountCent?: number;
  source?: string;
  sourceRef?: string | null;
  note?: string | null;
  operatorUserId?: string | null;
  createdAt?: string;
  // 785-R1：为哪名派驻人员花的（派驻登记）、哪一种费用；与派驻人员无关的行为空。
  dispatchRecordId?: string | null;
  dispatchCostKind?: string | null;
};

// 785-R2：派驻登记选项（一家店的全部派驻，含已结束的）；staffLabel 为「姓名（账号）」。
export type StaffDispatchOption = {
  dispatchRecordId: string;
  userId?: string;
  staffLabel?: string;
  companyId?: string;
  companyName?: string | null;
  merchantId?: string;
  startDate?: string;
  endDate?: string | null;
  status?: string;
};

// 785-R2：派驻人员非报酬费用逐人统计，一条派驻登记在一个来源（费用台账、库存领用）下一行；库存领用行金额可空。
export type MerchantExpenseDispatchCostRow = Omit<StaffDispatchOption, "status"> & {
  merchantName?: string | null;
  costSource?: string;
  uniformCent?: number | null;
  trainingCent?: number | null;
  suppliesCent?: number | null;
  otherCent?: number | null;
  totalCent?: number | null;
  unpricedCount?: number;
};

export type MerchantExpenseSummaryRow = {
  merchantId?: string;
  period?: string;
  expenseType?: string;
  totalCent?: number;
};

// 自动挂接金额漂移行（上游改账后台账净额与上游当前金额不一致；处置=红字冲销旧行+手工录入修正额）。
export type MerchantExpenseDriftRow = {
  entryId?: string;
  merchantId?: string;
  source?: string;
  sourceRef?: string;
  ledgerNetCent?: number;
  upstreamAmountCent?: number;
};

export type MerchantExpenseSyncResult = {
  period?: string;
  energyInserted?: number;
  propertyInserted?: number;
  rentInserted?: number;
  // 210-R1：工资单月结人工成本与派驻、营销人员提成拨付（含作废冲回）本次新挂接行数。
  payrollInserted?: number;
  // 511-R1：酒吧收款通路费本次新记行数（含退款冲回的负数行）。
  routeFeeInserted?: number;
  // 第 1112 条：酒吧赠出的停车抵免券月结成本本次新挂行数。
  parkingInserted?: number;
  drift?: MerchantExpenseDriftRow[];
  // 分红期间关账锁跳过清单：该月被 approved/paid 正式分红单覆盖（关账）的商户 id，自动挂接对其跳过。
  lockedMerchants?: string[];
};

// 持股分红（V299）：方案配置 / 期间计算单 / 算式明细行 / 期间作业结果。
export type DividendPlanRow = {
  id: string;
  merchantId?: string;
  principalUserId?: string;
  principalName?: string | null;
  platformShareBps?: number;
  periodType?: string;
  revenueDomains?: string[];
  includeInventoryCost?: boolean;
  expenseTypes?: string[];
  effectiveFrom?: string | null;
  status?: string;
  note?: string | null;
  updatedBy?: string | null;
  createdAt?: string;
  updatedAt?: string;
  // V303 扣除项三开关 + 发放保护线参数。
  lossCarryforwardEnabled?: boolean;
  arrearsOffsetEnabled?: boolean;
  payoutFloorEnabled?: boolean;
  payoutFloorBps?: number;
  payoutFloorFixedCent?: number;
  // V304 发放保护线留存·释放规则。
  reserveReleaseMode?: string;
  reserveReleaseDelayPeriods?: number;
  // 211-R2 发放付账日：全平台统一每月三个付账日中的第几个（1～3）。
  payoutPaySlot?: number | null;
  // 244-R1 分红周期上下限（按月数 1、3、6、12，ENUM:299「须同时配置上下限」）。
  periodMinMonths?: number | null;
  periodMaxMonths?: number | null;
  // 272-R1 平台（参股方）比例上下限（万分比，BSM:1775「须同时配置上下限」）。
  platformShareMinBps?: number | null;
  platformShareMaxBps?: number | null;
  // 234-R1 版本化（BSM:521）：调整理由、复核单号、待审期间是否申请停用；versionState 为后端按营业日判的版本状态
  // （pending/scheduled/in_force/superseded/rejected/expired）。
  reason?: string | null;
  reviewId?: string | null;
  stopRequested?: boolean;
  versionState?: string;
  // 第十八批 DR 段第 622 条（2026-12-15 18DR 控制席判定第 7 点）：待审批版本按该商户当前营业日的生效时机（passed 已过、today、future），其余版本为空。
  effectiveTiming?: string | null;
  // 第十八批 DS 段第 624 条 624-R1：改周期类型的已批准版本留下的过渡期标签（yyyy-MM~yyyy-MM），其余版本为空。
  transitionPeriodLabel?: string | null;
  // 234-R2 其他股东名单（BSM:1775 按工商登记比例分配；主理人比例＝100% − 平台 − 其他股东合计）。
  otherShareholders?: DividendShareholderRow[];
};

// 234-R2 方案版本上的其他股东：shareholderType individual 个人股东（代扣）/ company 公司股东（不代扣）；shareBps 持股比例（万分比）。
export type DividendShareholderRow = {
  id?: string;
  shareholderName?: string;
  shareholderType?: string;
  shareBps?: number;
  sortOrder?: number;
};

// 211-R1 整期暂不分红／暂缓分红登记行（第十八批裁决 43）：holdType skip 暂不分红 / defer 暂缓分红；lifted* 与 liftResult 为暂缓分红恢复登记。
export type DividendHoldRow = {
  id: string;
  merchantId?: string;
  periodLabel?: string;
  holdType?: string;
  reason?: string;
  negotiationResult?: string;
  recordedBy?: string;
  recordedAt?: string;
  liftedBy?: string | null;
  liftedAt?: string | null;
  liftResult?: string | null;
};

// 第十八批 AQ 段第 243 条 243-R1 酒吧关停结算（BSM:1787）：款项（itemType current_period 本次分红 / unpaid_dividend 已算未发分红 /
// reserve_pending 保护线待释放；id 与法律性质、处理方式、处理留痕在提交核实后才有）与登记（status open / pending_review / verified / closed）。
export type DividendCloseoutItem = {
  id?: string | null;
  itemType: string;
  periodLabel?: string | null;
  statementId?: string | null;
  statementStatus?: string | null;
  holdType?: string | null;
  arApItemId?: string | null;
  sourceType?: string | null;
  amountCent: number;
  legalNature?: string | null;
  handling?: string | null;
  handledNote?: string | null;
  handledBy?: string | null;
  handledAt?: string | null;
};

export type DividendCloseoutRow = {
  id: string;
  merchantId: string;
  closedBusinessDate: string;
  reason: string;
  status: string;
  reviewId?: string | null;
  createdBy?: string | null;
  createdAt?: string | null;
  submittedBy?: string | null;
  submittedAt?: string | null;
  closedBy?: string | null;
  closedAt?: string | null;
  sourceSettlementId?: string | null;
  exitRejectedAt?: string | null;
  exitReviewRequired?: boolean;
  exitReviewedBy?: string | null;
  exitReviewedAt?: string | null;
  exitReviewNote?: string | null;
  exitDecision?: string | null;
  resumeReviewId?: string | null;
  liquidationNote?: string | null;
  liquidationEvidenceIds?: string[] | null;
  liquidationRegisteredBy?: string | null;
  liquidationRegisteredAt?: string | null;
  closeoutItems?: DividendCloseoutItem[] | null;
};

// 第十八批 AX 段第 271 条 271-R1 全平台统一分红代扣个税税率版本（BSM:1776）：effectiveFrom 为空＝出厂版本自始有效；
// status pending_review 审批中 / approved 已生效 / rejected 已驳回 / withdrawn 已撤回（同 V863 chk_dtrv_status，第十八批 DS 段第 710 条）；
// roundingMode 舍入方式（第 697 条，HALF_UP / DOWN / UP，出厂版本为空＝未填须另报版本）。
export type DividendTaxRateRow = {
  id: string;
  rateBps?: number;
  minBps?: number | null;
  maxBps?: number | null;
  effectiveFrom?: string | null;
  status?: string;
  reason?: string | null;
  reviewId?: string | null;
  createdBy?: string | null;
  createdAt?: string | null;
  roundingMode?: string | null;
};

// 第十八批 AX 段第 273 条 273-R1 公司向酒吧借款（PGM:436）：outstandingCent 为所挂应付的未还本息；status 按该酒吧当前营业日判
// （not_due 未到期 / due 已到期未还 / overdue 逾期未还 / repaid 已还清）。
export type DividendBarLoanRow = {
  id: string;
  merchantId?: string;
  lenderEntityId?: string | null;
  lenderName?: string;
  principalCent?: number;
  annualRateBps?: number;
  interestCent?: number;
  lentOn?: string;
  dueDate?: string;
  repayOrder?: number;
  note?: string | null;
  evidenceAttachmentIds?: string[];
  arApItemId?: string;
  itemNo?: string;
  outstandingCent?: number;
  status?: string;
  createdBy?: string | null;
  createdAt?: string | null;
};

// V304 发放保护线留存·待释放/已释放台账行。
export type DividendReserveLedgerRow = {
  statementId?: string;
  merchantId?: string;
  principalUserId?: string;
  periodLabel?: string;
  periodStart?: string;
  periodEnd?: string;
  statementStatus?: string;
  reserveWithheldCent?: number;
  released?: boolean;
  triggerType?: string | null;
  releasedBy?: string | null;
  releasedAt?: string | null;
};

export type DividendStatementRow = {
  id: string;
  merchantId?: string;
  planId?: string;
  kind?: string;
  periodLabel?: string;
  periodStart?: string;
  periodEnd?: string;
  principalUserId?: string;
  platformShareBps?: number;
  taxRateBps?: number;
  // 第十八批 AX 段 271-R1 出单所用全平台统一代扣税率版本（BSM:521 固化在单上）。
  taxRateVersionId?: string | null;
  // 第十八批 AX 段 273-R2 出单先偿的到期未还借款本息（distributableCent 已减去本项）。
  loanRepaymentCent?: number;
  revenueDomains?: string[];
  includeInventoryCost?: boolean;
  expenseTypes?: string[];
  revenueCent?: number;
  costCent?: number;
  expenseCent?: number;
  netProfitCent?: number;
  distributableCent?: number;
  platformShareCent?: number;
  principalGrossCent?: number;
  taxCent?: number;
  principalNetCent?: number;
  noCostBasisCount?: number;
  status?: string;
  rejectReason?: string | null;
  arApItemId?: string | null;
  createdAt?: string;
  updatedAt?: string;
  // V303 三扣除入账留痕：亏损结转链 / 欠款抵扣 / 留存 / 实发额（挂应付发放口径）。
  lossCarryforwardEnabled?: boolean;
  lossCarryforwardInCent?: number;
  lossCarryforwardAppliedCent?: number;
  lossCarryforwardAfterCent?: number;
  arrearsOffsetCent?: number;
  reserveWithheldCent?: number;
  payoutCent?: number;
  // FS-014 财务登记的依法可分配金额快照（未登记为空；正式单须先登记才可提交审阅）。
  legalDistributableCent?: number | null;
  // 210-R3 该期税费：已生效税费实际申报金额合计（净利润已扣；逐税种见 tax_period 明细行）。
  periodTaxCent?: number;
  // 234-R2 其他股东应得合计；多方各自四舍五入的尾差（带符号，由该酒吧公司承担）。
  otherShareholdersGrossCent?: number;
  roundingResidualCent?: number;
};

export type DividendStatementLineRow = {
  id: string;
  statementId?: string;
  merchantId?: string;
  seq?: number;
  lineType?: string;
  amountCent?: number;
  detail?: string | null;
  createdAt?: string;
};

export type DividendStatementDetail = {
  statement?: DividendStatementRow;
  lines?: DividendStatementLineRow[];
};

export type DividendComputeSkipRow = {
  merchantId?: string;
  reason?: string;
};

export type DividendComputeResult = {
  periodLabel?: string;
  kind?: string;
  computed?: DividendStatementRow[];
  skipped?: DividendComputeSkipRow[];
};

export type MerchantZoneSettlementRow = {
  id: string;
  contractId?: string;
  triggerType?: string;
  status?: string;
  settlementItems?: unknown[];
  disputeReason?: string | null;
  disputeResolution?: string | null;   // HP-C04（V498）：主管裁决结论与诉讼/仲裁结果
  resolvedAt?: string | null;
  createdAt?: string;
  updatedAt?: string;
};

export type MerchantZoneContractRow = {
  id: string;
  merchantId?: string;
  effectiveDate?: string;
  expiryDate?: string;
  fitoutDeadline?: string | null;
  rentFreeStart?: string | null;   // 第十八批 DV 段 485-R1：免租起止日与租金递增（未约定为 null）
  rentFreeEnd?: string | null;
  increase?: { mode?: string; value?: number; everyMonths?: number } | null;
  lifecycleStatus?: string;
  depositCent?: number | null;
  projectId?: string;
  spaceIds?: string[];
  renewedFromContractId?: string | null;
  createdAt?: string;
  updatedAt?: string;
};

export type MerchantScopeBillRow = {
  id: string;
  merchantId?: string;
  billNo?: string;
  title?: string;
  totalAmount?: number | string;
  status?: string;
  authorizedScope?: string;
  auditEvidenceRef?: string;
  createdAt?: string;
  updatedAt?: string;
};



// 平台域（platform）后端 JSON 为 snake_case（application.yml 全局 SNAKE_CASE），
// adminClient.unwrap 已把响应键统一转 camelCase——前端按「后端真实字段的 camel 形」读。
// 旧的臆造字段（name/code/orgType、displayName/companyName 等）后端不存在，保留 optional 供他页过渡，勿再新增读取。
export type BusinessEntityRow = {
  id: string;
  entityName?: string;
  entityRole?: string;
  unifiedSocialCreditCode?: string;
  legalRepresentative?: string;
  bankAccountRef?: string;
  status?: string;
  createdAt?: string;
  name?: string;
  code?: string;
  orgType?: string;
};

export type GovernanceProjectRow = {
  id: string;
  merchantId?: string;
  venueType?: string;
  name?: string;
  code?: string;
  floor?: string;
  capacity?: number;
  status?: string;
  ownerPerson?: string;
  address?: string;
  businessScope?: string;
};

export type GovernanceSpaceRow = {
  id: string;
  projectId?: string;
  merchantId?: string;
  parentSpaceId?: string;
  spaceName?: string;
  spaceType?: string;
  floorNo?: string;
  areaSquareMeter?: number | string;
  status?: string;
  // 第十八批 BL 段第 388 条 388-R1（PGM:470）：用途、负责人（员工账号编号）。
  purpose?: string;
  ownerUserId?: string;
  // 旧臆造字段（保留 optional 防他页引用报错）
  venueId?: string;
  areaId?: string;
  name?: string;
  code?: string;
  areaType?: string;
  pointType?: string;
};

export type MerchantAdmissionRow = {
  id: string;
  merchantName?: string;
  merchantType?: string;
  businessEntityId?: string;
  contractEntityId?: string;
  settlementEntityId?: string;
  contactName?: string;
  contactPhone?: string;
  ownerPerson?: string;
  mallBlockCode?: string;
  areaSquareMeter?: number | string;
  leasedAreaSquareMeter?: number | string;
  secondaryContactName?: string;
  secondaryContactPhone?: string;
  rentPerSquareMeter?: number | string;
  cooperationForm?: string;
  status?: string;
  createdAt?: string;
  admissionStep?: string;
  organizationId?: string;
  displayName?: string;
  companyName?: string;
  riskLevel?: string;
  auditEvidenceRef?: string;
  // V259 存档/删除范式：archivedAt 非空=已存档；deleteStatus none|pending|approved。
  archivedAt?: string | null;
  deleteStatus?: string;
  // FS-024：业态为其他时的主管公司与指定理由（后端 supervising_company_id / supervising_company_reason）。
  supervisingCompanyId?: string | null;
  supervisingCompanyReason?: string | null;
};

export type SubjectBindingRow = {
  id: string;
  merchantId?: string;
  operationEntityId?: string;
  contractEntityId?: string;
  settlementEntityId?: string;
  status?: string;
  effectiveFrom?: string;
  effectiveTo?: string;
  changeReason?: string;
};

// 第十八批 AN 段第 231 条 231-R1：按后端 ProductionReadinessItemResponse 取页面用到的键（经客户端转驼峰）。
export type ReadinessItemRow = {
  id: string;
  itemName?: string;
  ownerDepartment?: string;
  ownerPerson?: string | null;
  status?: string;
  targetDate?: string | null;
  evidenceLink?: string | null;
  blockingScope?: string | null;
  fallbackMode?: string | null;
};

// 集中数据清理作业（Tier-D 集中清理工具；对应后端 DataCleanupJobRecord）。
export type DataCleanupJobRow = {
  id: string;
  scopeType: string;
  filterParams?: Record<string, unknown>;
  status: string;
  previewCount: number;
  previewSample?: { id: string; archivedAt?: string | null }[];
  reason?: string | null;
  requestedBy?: string | null;
  requestedAt?: string | null;
  approvedBy?: string | null;
  approvedAt?: string | null;
  executedAt?: string | null;
  deletedCount?: number | null;
};

// 真操作留痕行（audit_events 表；对应后端 AuditEvent record 的 JSON 字段）。
// 与 AuditEventRow（证据表 evidence.events）不同：这是「谁/何时/对什么对象/做了什么/结果」的操作日志。
export type AuditOperationEventRow = {
  id?: string;
  occurredAt?: string;
  eventName?: string;
  eventResult?: string;
  actorType?: string;
  actorId?: string;
  actorName?: string | null;
  terminal?: string;
  permissionCode?: string;
  businessType?: string;
  businessId?: string;
  businessName?: string | null;
  requestId?: string;
  eventCategory?: string;
  subjectType?: string;
  metadata?: Record<string, unknown>;
};

// KPI 统一明细（指标登记簿，2026-07-18 方案A）：GET /api/v1/analytics/metric-detail 响应。
export type MetricDetailColumn = { key: string; label: string };

export type MetricDetailPayload = {
  metricKey: string;
  name: string;
  valueType: "additive" | "ratio" | "balance";
  unit: string;
  caliber: string;
  source: string;
  part: "numerator" | "denominator" | null;
  from: string | null;
  to: string | null;
  dataAsOf: string;
  summaryValue: number | string | null;
  numeratorValue?: number | string | null;
  denominatorValue?: number | string | null;
  summaryNote?: string | null;
  columns: MetricDetailColumn[];
  rows: Array<Record<string, unknown>>;
  page: number;
  size: number;
  totalRows: number;
  traceLinkPageId?: string | null;
  traceLinkColumnKey?: string | null;
  // ROOT-04：按维度分列、不出标量的指标（采购到货按商品及单位，裁决 M01）的分组表头与分组合计；其余为 null。
  groupColumns?: MetricDetailColumn[] | null;
  groups?: Array<Record<string, unknown>> | null;
};

// ── 积分/券统一台账（V301 方案A）：定义/实例/核销记录/全部券聚合 ──────────
export type VoucherDefinitionRow = {
  id: string;
  name?: string;
  voucherKind?: string;
  redeemMethod?: string;
  settlementMode?: string;
  merchantId?: string | null;
  // 操作员裁决 2026-10-20 第三轮第 9 条：券定义商户的业态（后端只读派生）；bar 的折扣券须在结账时抵扣。
  merchantType?: string | null;
  faceValueCent?: number | null;
  inventoryItemId?: string | null;
  stockLocationId?: string | null;
  stockQuantity?: number | null;
  internalPriceCent?: number | null;
  validDays?: number | null;
  validUntil?: string | null;
  status?: string;
  createdAt?: string;
  updatedAt?: string;
};

export type VoucherInstanceRow = {
  id: string;
  definitionId?: string;
  customerId?: string;
  code?: string;
  sourceType?: string;
  sourceRef?: string | null;
  status?: string;
  issuedAt?: string;
  expiresAt?: string | null;
  redeemedAt?: string | null;
  revokedAt?: string | null;
  revokeReason?: string | null;
  createdAt?: string;
  updatedAt?: string;
};

export type VoucherRedemptionRow = {
  id: string;
  voucherInstanceId?: string;
  definitionId?: string;
  voucherKind?: string;
  customerId?: string;
  merchantId?: string | null;
  operatorUserId?: string | null;
  redeemMethod?: string;
  settlementMode?: string;
  settlementAmountCent?: number | null;
  arApItemId?: string | null;
  stockMovementRef?: string | null;
  note?: string | null;
  redeemedAt?: string;
  createdAt?: string;
};

// "全部券"聚合行（读层并入：统一台账 ∪ 通票第三方合作券，计次模型带剩余次数）。
export type VoucherOverviewRow = {
  id: string;
  source?: string;
  name?: string;
  voucherKind?: string;
  customerId?: string | null;
  status?: string;
  remainingTimes?: number | null;
  expiresAt?: string | null;
};

// 财务退款：请求成功不等于实际退款成功。
export type ArApPaymentRow = { id: string; arApItemId: string; amountCent: number; paymentMethod: string; paymentTime: string; bankFlowRef?: string | null; createdAt: string };
export type FinanceRefundRow = {
  id: string; targetId: string; refundAmountCent: number; reason: string; refundChannel: string; refundDirection: string;
  status: "requested" | "processing" | "failed" | "success"; createdAt: string; sourceType: "ar_ap_payment" | "stored_value_account" | "service_order";
  merchantId?: string | null; projectId?: string | null; requestedBy: string; originalPaymentRef?: string | null;
  gatewayProvider?: string | null; gatewayRef?: string | null; updatedAt: string; succeededAt?: string | null;
};
export type FinanceRefundDetail = { refund: FinanceRefundRow; attempts: {
  id: string; refundId: string; operation: "submit" | "retry" | "query" | "execution" | "confirm"; status: string;
  gatewayProvider?: string | null; gatewayRef?: string | null; message?: string | null;
  paymentReference?: string | null; paymentOperatorId?: string | null; verifiedBy?: string | null;
  evidenceAttachmentIds: string[]; createdAt: string;
}[] };
export type ContractRentBillRow = { id: string; contractId: string; merchantId: string; projectId: string; period: string; feeType: string; amountCent: number; arApItemId: string; createdAt: string; turnoverRuleId: string | null };
