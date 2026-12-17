package com.kltb.accounting.core.infrastructure.job;

import com.kltb.accounting.core.infrastructure.config.MessagingFeatureProperties;
import com.kltb.accounting.core.infrastructure.messaging.LocalMessageService;
import com.kltb.accounting.core.infrastructure.persistence.entity.LocalMessagePO;
import com.xxl.job.core.handler.annotation.XxlJob;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 余额不足补偿扫描。默认关闭。打开后也只告警候选消息，不入账、不冲账。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PostingCompensationJobHandler extends AbstractXxlJobHandler {

    private final MessagingFeatureProperties messagingFeatureProperties;
    private final LocalMessageService localMessageService;

    @Override
    protected String jobName() {
        return "POSTING-COMPENSATION-JOB";
    }

    @XxlJob("postingCompensationJob")
    public void execute() {
        initContext();
        scan();
    }

    void scan() {
        if (messagingFeatureProperties == null || !messagingFeatureProperties.isCompensationEnabled()) {
            log.info("[{}] 自动补偿未开启，本次不入账、不冲账", jobName());
            return;
        }
        List<LocalMessagePO> candidates = localMessageService.selectCompensationCandidates(100);
        log.error("[{}] 发现 {} 条余额不足候选。自动补记未开放，本次只告警", jobName(),
                candidates == null ? 0 : candidates.size());
    }
}
