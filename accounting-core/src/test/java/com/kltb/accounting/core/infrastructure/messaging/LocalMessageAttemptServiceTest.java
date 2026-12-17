package com.kltb.accounting.core.infrastructure.messaging;

import com.kltb.accounting.core.infrastructure.config.MessagingFeatureProperties;
import com.kltb.accounting.core.infrastructure.redis.DistributedLockTemplate;
import com.kltb.accounting.core.shared.exception.ServiceException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class LocalMessageAttemptServiceTest {

    @Mock
    private MessagingFeatureProperties messagingFeatureProperties;
    @Mock
    private LocalMessageService localMessageService;
    @Mock
    private DistributedLockTemplate distributedLockTemplate;
    @Mock
    private TransactionTemplate transactionTemplate;
    @InjectMocks
    private LocalMessageAttemptService localMessageAttemptService;

    @Test
    void appendAttempt_whenSwitchOff_rejectsWithoutWriting() {
        when(messagingFeatureProperties.isAttemptAppendEnabled()).thenReturn(false);

        assertThatThrownBy(() -> localMessageAttemptService.appendAttempt("E001", "补记"))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("追加尝试未开启");

        verify(localMessageService, never()).save(org.mockito.ArgumentMatchers.any());
    }
}
