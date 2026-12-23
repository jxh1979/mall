-- 文件版本：V0.01
-- V968：第十八批 FS 段第 602 条（规矩 37，名不副实的改名）：service.catalog.approve 由 V272 命名为「批准删除服务目录」。服务目录删除只认最高权限本人批准后
-- （第 249 条；BSM「删除一律须由具备最高权限的人审批通过后执行，不设例外」），其他持码人只剩管理费草案复核转正一个用处。只改显示名，权限码与授予不变。
UPDATE permissions SET permission_name = '复核转正服务目录管理费草案' WHERE permission_code = 'service.catalog.approve';
