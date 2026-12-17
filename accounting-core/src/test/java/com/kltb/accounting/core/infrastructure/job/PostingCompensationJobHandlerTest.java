package com.kltb.accounting.core.infrastructure.job;

import com.kltb.accounting.core.infrastructure.config.MessagingFeatureProperties;
import com.kltb.accounting.core.infrastructure.messaging.LocalMessageService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PostingCompensationJobHandlerTest {

    @Mock
    private MessagingFeatureProperties messagingFeatureProperties;
    @Mock
    private LocalMessageService localMessageService;

    @Test
    void scan_whenSwitchOff_doesNotQueryOrPost() {
        when(messagingFeatureProperties.isCompensationEnabled()).thenReturn(false);
        PostingCompensationJobHandler handler = new PostingCompensationJobHandler(
                messagingFeatureProperties, localMessageService);

        handler.scan();

        verify(localMessageService, never()).selectCompensationCandidates(org.mockito.ArgumentMatchers.anyInt());
    }

    @Test
    void scan_whenSwitchOn_listsCandidatesWithoutPosting() {
        when(messagingFeatureProperties.isCompensationEnabled()).thenReturn(true);
        when(localMessageService.selectCompensationCandidates(100)).thenReturn(List.of());
        PostingCompensationJobHandler handler = new PostingCompensationJobHandler(
                messagingFeatureProperties, localMessageService);

        handler.scan();

        verify(localMessageService).selectCompensationCandidates(100);
    }
}
