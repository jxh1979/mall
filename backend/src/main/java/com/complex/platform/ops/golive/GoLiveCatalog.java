package com.complex.platform.ops.golive;

// 文件版本：V0.12

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 第 1058 条 1058-R1：上线流程的名单，照 BSM「上线前必须指定的工作」六类原文拆成 46 项，先后即页面先后。写死在代码里，不建名单表。
 * 自动项由 {@link GoLiveChecks} 的同键检查核对；人工项的 need 是没填时写给负责人看的「还差什么」。
 */
final class GoLiveCatalog {

    record CatalogItem(String key, String category, String name, boolean auto, String need, String where, String owner, List<String> pageIds) {
    }

    private static final String PEOPLE = "人员与权限";
    private static final String SALES = "卖票与会员";
    private static final String PAYMENT = "收款与退款";
    private static final String SITE = "门店与现场";
    private static final String SETTLEMENT = "月底结账与发薪";
    private static final String EXTERNAL = "对外接入与安装";
    private static final String REVIEWED = "提交后由另一位同事在「结算配置中心」复核转正，最高权限本人提交即生效";

    static final List<CatalogItem> ITEMS = List.of(
            auto(PEOPLE, "company_profiles", "综合体和各公司的正式资料", "公司资料在「组织与商户档案」，综合体在「集团/综合体拓扑」",
                    "平台管理员和财务按营业执照填", "ADM-GOV-002", "ADM-GOV-001"),
            auto(PEOPLE, "company_links", "哪家公司管哪个综合体", "「组织与商户档案」公司详情的「管哪些综合体」", "最高权限本人", "ADM-GOV-002"),
            auto(PEOPLE, "positions_accounts", "岗位和账号", "「权限模板」配岗位能办什么，「员工账号」开账号，「访问治理工作台」定岗授权",
                    "平台管理员办理，人事定每个人的岗位和职级", "ADM-ACC-002", "ADM-ACC-001", "ADM-ACC-003"),
            auto(PEOPLE, "direct_superiors", "直接上级", "「组织层级与审批线」逐人填直接上级", "平台管理员录入，人事和各部门负责人给名单", "ADM-ACC-004"),
            auto(PEOPLE, "approval_permissions", "审批和办理权限都有人持有", "「访问治理工作台」授权，高危权限由最高权限本人先授出；"
                    + "会员等级、积分、四流核对、结算配置的全国默认与付账日、退款额度、节假日等经营参数、终端开关和工作手机白名单是全国一份，岗位要勾「可以查看全部项目」",
                    "最高权限本人授首批，各部门负责人报名单", "ADM-ACC-003"),
            manual(PEOPLE, "shop_owners", "每家店的店长、当班经理和财务负责人", "写明每家店的店长、当班经理和财务负责人各是谁", "在本页填写",
                    "各平台公司负责人提名"),
            auto(PEOPLE, "bar_owner_accounts", "酒吧的老板账号", "「组织与商户档案」商户档案的「老板账号」：自营店填指定的门店负责人，租赁店填承租老板",
                    "娱乐平台公司提名，平台管理员录入", "ADM-GOV-002"),
            manual(PEOPLE, "project_owner", "综合体的项目负责人", "写明项目负责人的姓名和账号", "在本页填写", "各平台公司负责人提名"),
            auto(PEOPLE, "approval_lines", "各条审批线的起点人", "「组织层级与审批线」填财务、税务、法务、业务、运营五条线的起点人",
                    "各部门负责人定人，平台管理员录入", "ADM-ACC-004"),
            auto(PEOPLE, "hr_owners", "各部门人力负责人", "「组织层级与审批线」填部门人力负责人和员工所属审批线", "人力中心定人，平台管理员录入",
                    "ADM-ACC-004"),
            manual(PEOPLE, "master_key_keeper", "最高权限授权 U 盘的保管人", "写明 U 盘的保管人", "在本页填写", "最高权限本人"),
            auto(PEOPLE, "master_key_profile", "最高权限本人的预留手机号、预留人脸和平台管理员人数上限",
                    "「访问治理工作台」的「最高权限钥匙」，提醒天数也在这里填；人数上限在同页的「平台管理员」", "最高权限本人", "ADM-ACC-003"),

            auto(SALES, "ticket_sellers", "每种门票由哪家公司销售", "「门票积分配置」的「合同销售主体」，批准后要在生效前公告",
                    "票务运营或财务提交，域主管公司终审", "ADM-TKT-004"),
            auto(SALES, "ticket_rewards", "每种门票送多少积分和成长值", "「门票积分配置」的「门票固定积分」和「门票成长值」，不送就填 0，批准后要在生效前公告",
                    "票务运营提交，域主管公司终审", "ADM-TKT-004"),
            auto(SALES, "national_points", "全国积分参数", "「门票积分配置」的「全国积分等待与发行单价」，商户等待时长也要填",
                    "财务或会员运营提交，顶层平台公司终审", "ADM-TKT-004"),
            auto(SALES, "industry_rates", "各业态积分和成长值的获取率", "「门票积分配置」的「商户业态积分获取率」和「商户业态成长值规则」，排在全国积分参数生效之后",
                    "会员运营或财务提交，积分结算中心和顶层平台公司终审", "ADM-TKT-004"),
            auto(SALES, "member_levels", "会员等级的门槛和倍率", "「会员等级与忠诚度」：升级门槛、积分倍率、生日倍率和连续签到奖励，都连同上限和下限；"
                    + REVIEWED, "全国会员运营负责人", "ADM-CUS-004"),
            auto(SALES, "ticket_service_fee", "门票综合服务费", "「结算配置中心」的「门票综合服务费」，连同上限和下限", "财务提交，娱乐平台公司负责人确认", "ADM-STL-001"),
            auto(SALES, "entitlement_prices", "票内权益的内部结算价", "「内部结算价目录」；通票的赠送权益预估成本在「结算配置中心」", "提供商品的商户提交，域主管公司审批",
                    "ADM-STL-003", "ADM-STL-001"),
            auto(SALES, "customer_terms", "会员条款和隐私条款正文", "没有页面，定稿后由信息技术替换条款文件并重新出包", "法务定稿，平台公司负责人确认"),

            manual(PAYMENT, "payment_channels", "线上收款渠道", "写明已接通哪些收款渠道，附实收一笔、实退一笔的凭证", "在本页填写；渠道开关在「第三方开关」",
                    "财务签约并定收款账户，信息技术接入", "ADM-INT-003"),
            auto(PAYMENT, "route_fees", "通路费和销售渠道费", "「结算配置中心」的「渠道费用（通路费／销售渠道费）」：每个收款渠道各填一行「通路费」，"
                    + "每个已接的第三方售卖渠道「通路费」「销售渠道费」两种都要填，连同上限和下限", "财务", "ADM-STL-001"),
            auto(PAYMENT, "refund_limits", "各岗位的退款额度", "「退款分级授权」，连同上限和下限；" + REVIEWED, "财务负责人定额度，平台管理员录入", "ADM-FIN-003"),
            auto(PAYMENT, "service_pay_code", "公司收款码", "「服务点单」的公司收款码，每家酒吧各填一个", "财务提供收款码，服务点单管理员录入", "ADM-SVC-001"),

            auto(SITE, "deposit_rules", "订台定金规则", "「卡座与订台」的「定金规则」", "各酒吧店长定数值，娱乐平台公司核对", "ADM-BAR-001"),
            auto(SITE, "parking_rates", "停车收费和抵免", "「停车场工作台」填收费、停车抵免券三项参数和接口编号（信息技术给编号），「内部结算价目录」填停车抵免每小时价",
                    "城市项目公司运营定价，财务核对", "ADM-PARK-001", "ADM-STL-003"),
            auto(SITE, "sensitive_range", "敏感操作的地理范围", "「经营参数」的「敏感操作授权范围」", "项目负责人给坐标和半径，平台管理员录入",
                    "ADM-ANA-003"),
            auto(SITE, "redeem_devices", "核销设备", "闸机和扫码设备在「终端设备」登记；手机、平板、一体机在员工端「设备绑定」登记",
                    "信息技术或设备管理员", "ADM-TER-002"),
            auto(SITE, "work_phones", "工作手机", "在每台工作手机员工端的「设备绑定」登记并填持有员工，「终端设备」可查看；预装软件和网站清单在「工作手机白名单」",
                    "信息技术登记，店长分配到人", "ADM-TER-002", "ADM-TER-003"),
            auto(SITE, "wine_storage", "存酒库房", "「库存台账」的库房区，类型选「存酒区」", "店长或仓管", "ADM-INV-001"),
            auto(SITE, "alarm_deadlines", "设备告警时限", "「楼宇运营工作台」的「告警响应时限」，设施工单时限也在这里；商户服务工单的处理时限在「商户服务工单」；"
                    + "每一格都要填时限和上下限", "物业主管",
                    "ADM-FAC-001", "ADM-MER-001"),
            auto(SITE, "penalty_bounds", "商户扣分上下限", "「商户处罚记录」的单次扣分上下限", "城市项目公司运营", "ADM-GOV-010"),
            auto(SITE, "holidays", "节假日日历", "「经营参数」的「节假日日历」，要有全部项目范围的人填；场地营业时间在「场地营业时间」", "运营或财务专人", "ADM-ANA-003", "ADM-GOV-008"),
            auto(SITE, "parameter_bounds", "各项业务参数的上限和下限", "「合同生命周期工作台」填押金收取月数、押金退还等待期、欠费清退月数、合同审批级数、铺位到期颜色和提前天数，各合同的计租面积；"
                            + "「结算配置中心」填高价值判定阈值、通票凑整允许误差、通票分账档位比例和调整通告期、短期经营激励期限、账单异议期、生效日期范围、"
                            + "现场打折下限、"
                            + "各酒吧提成费率变更通告期、卡座提成费率；"
                            + "「持股分红」填分红代扣税率；「对账差异」填停留时限；「门票积分配置」填会员等级的统计周期、保护期和降级通知天数、待追回积分豁免线、"
                            + "通用卡充值赠送比例；「储值规则配置」填商户卡退出公示天数；"
                            + "「客人账号管理」填注销与注册合计次数、受限时长、出入次数预警；「票务策略」填门票到期提醒、订台到店提醒、通票最低赠酒杯数，"
                            + "学生票、新人票、多人票价；"
                            + "下单支付时限出厂已按 5 分钟、1 至 30 分钟定好，要改也在这里；"
                            + "「提醒与留存天数配置」填存酒有效期、转存次数、顺延天数、人工核实取酒笔数、线索未跟进和合同续约提醒天数；"
                            + "「主管复核与违规阻断」填补录期限和录音提前量、各类审批时限；「项目与场次」填游乐项目运营容量（软上限）；"
                            + "「安全巡检/事故」填游乐项目抽检间隔、巡检点位；「合规到期提醒台账」填证照预警提前月数和宽限期；"
                            + "「组织与商户档案」填各酒吧的待清台提醒、出酒损耗率、转台次数、到店后保留时长、员工代订爽约率、账单调整复核层级；"
                            + "「酒吧小费与服务费」填卡座服务费收费比例；「营业日配置」填综合体和每家酒吧的营业日；「已存档内容」填一次性存档条数；"
                            + "「薪酬与请假」填员工扣除合计上限；「能源工作台」填能耗核实期限、主管和异常阈值；「物业费管理」填单价和上下限（" + REVIEWED + "）；"
                            + "「经营参数」填经营指标异常提醒灵敏度",
                    "各业务负责人给上下限，财务或最高权限本人审批", "ADM-CONT-001", "ADM-STL-001", "ADM-FIN-007", "ADM-FIN-002", "ADM-TKT-004",
                    "ADM-CUS-001", "ADM-TKT-001", "ADM-ANA-011", "ADM-GOV-006", "ADM-AMU-003", "ADM-COMP-001", "ADM-GOV-002", "ADM-BAR-007", "ADM-AMU-008",
                    "ADM-CUS-005", "ADM-OPS-003", "ADM-STF-002", "ADM-ENE-001", "ADM-FIN-004", "ADM-AMU-001", "ADM-ANA-003"),

            auto(SETTLEMENT, "working_calendars", "工作日日历", "工作日与银行工作日日历在「门票积分月结」，算工资日历在「薪酬与请假」", "财务和人事按国家放假安排录入",
                    "ADM-FIN-008", "ADM-STF-002"),
            auto(SETTLEMENT, "pay_days", "付账日、出账日和发薪日", "「结算配置中心」的「付账日与钱路指派」，发薪日也在这里填", "财务提交，另一名财务或负责人批准",
                    "ADM-STL-001"),
            auto(SETTLEMENT, "points_billing", "积分月结", "「门票积分月结」的全国账期", "财务提交，顶层平台公司终审", "ADM-FIN-008"),
            auto(SETTLEMENT, "four_flow", "封账前的四流核对", "「对账差异」的「封账四流核对配置」", "财务填，直接上级审批", "ADM-FIN-002"),
            auto(SETTLEMENT, "tax_and_invoice", "各公司税率和开票项目", "税率连同上限和下限在「税费申报登记」，开票项目在「开票清单」的「开票规则」；收入归哪家公司在「结算配置中心」的「收入流业态归因」",
                    "财务提交，财务、税务、法务三线审批", "ADM-FIN-010", "ADM-STL-002", "ADM-STL-001"),
            auto(SETTLEMENT, "dividend_plans", "分红方案", "「持股分红」", "财务按工商登记填，最高权限本人审批", "ADM-FIN-007"),
            auto(SETTLEMENT, "service_fee_split", "服务费分配", "「酒吧小费与服务费」的「商户服务费分配」", "酒吧主理人与娱乐平台公司共同定", "ADM-BAR-007"),
            auto(SETTLEMENT, "salary_plans", "员工薪资方案和个税税表", "薪资方案在「薪酬与请假」，绩效规则（基础分、三档系数、升降档条件、扣分标准）也在这里；税表在「税表与专业认定」",
                    "人事起草薪资方案和绩效规则，绩效规则由该公司总经理批；财务起草税表",
                    "ADM-STF-002", "ADM-STF-003"),

            manual(EXTERNAL, "sms_voice", "短信和语音服务商", "写明短信和语音服务商，附试发、试打成功的凭证", "在本页填写；短信开关在「短信通知开关」",
                    "信息技术选服务商并接入", "ADM-INT-004"),
            manual(EXTERNAL, "server_domain_cert", "正式服务器、域名和证书", "写明正式服务器、域名和证书到期日", "在本页填写", "信息技术负责人"),
            manual(EXTERNAL, "app_release", "App 签名和发布资料", "写明签名保管人、安卓包名、小程序编号和苹果发布入口", "在本页填写",
                    "信息技术制作，运营以公司名义注册账号"),
            manual(EXTERNAL, "backup_drill", "备份位置、备份失败通知人和一次恢复演练", "写明备份位置和失败通知人，附恢复演练记录", "在本页填写", "信息技术负责人"));

    private GoLiveCatalog() {
    }

    static Set<String> autoKeys() {
        return ITEMS.stream().filter(CatalogItem::auto).map(CatalogItem::key).collect(Collectors.toSet());
    }

    private static CatalogItem auto(String category, String key, String name, String where, String owner, String... pageIds) {
        return new CatalogItem(key, category, name, true, null, where, owner, List.of(pageIds));
    }

    private static CatalogItem manual(String category, String key, String name, String need, String where, String owner, String... pageIds) {
        return new CatalogItem(key, category, name, false, need, where, owner, List.of(pageIds));
    }
}
