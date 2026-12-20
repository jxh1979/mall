package com.complex.platform.contract;

// 文件版本：V0.01

import java.util.List;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 DV 段 583-R3（JDV-19「草稿（含驳回退回起草）可以改所租铺位」；PGM:524「维护合同状态、期限、面积、空间……」；PGM:540「任一节点驳回则
 * 整单退回起草」）：草稿编辑带了所租铺位，就整组替换该合同的铺位绑定（contract_spaces）。调用方（ContractService 草稿编辑）已锁合同行、核过草拟中，
 * 并按起草同口径校验过铺位；合同没带项目时取第一间铺位的项目（同生效）。
 */
@Component
class ContractDraftSpaces {

    private final NamedParameterJdbcTemplate jdbc;
    private final ContractRepository repository;

    ContractDraftSpaces(NamedParameterJdbcTemplate jdbc, ContractRepository repository) {
        this.jdbc = jdbc;
        this.repository = repository;
    }

    void replace(String contractId, List<String> spaceIds, String projectId) {
        jdbc.update("DELETE FROM contract_spaces WHERE contract_id = :contract_id",
                new MapSqlParameterSource("contract_id", contractId));
        if (!spaceIds.isEmpty()) {
            repository.bindContractSpaces(contractId, spaceIds,
                    projectId != null ? projectId : repository.findSpaceProjectId(spaceIds.get(0)));
        }
    }
}
