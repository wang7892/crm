package cn.cordys.crm.aiagent.controller;

import cn.cordys.common.response.handler.RestControllerExceptionHandler;
import cn.cordys.context.OrganizationContext;
import cn.cordys.crm.aiagent.service.AiAgentDatasourceService;
import cn.cordys.security.SessionUtils;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AiAgentDatasourceUploadErrorTest {
    @Test void expectedUploadValidationReturnsMessageWithoutJavaStackTrace() throws Exception {
        var service = mock(AiAgentDatasourceService.class);
        when(service.upload(anyString(), any(), anyString(), anyString(), anyString()))
                .thenThrow(new IllegalArgumentException("请选择不超过 50MB 的 Excel/CSV 文件"));
        var mvc = MockMvcBuilders.standaloneSetup(new AiAgentDatasourceController(service))
                .setControllerAdvice(new RestControllerExceptionHandler()).build();
        try (var organization = mockStatic(OrganizationContext.class); var session = mockStatic(SessionUtils.class)) {
            organization.when(OrganizationContext::getOrganizationId).thenReturn("org");
            session.when(SessionUtils::getUserId).thenReturn("user");
            var response = mvc.perform(multipart("/ai-agent/datasources/upload")
                            .file(new MockMultipartFile("file", "data.xlsx", "application/octet-stream", new byte[]{1}))
                            .param("name", "Data"))
                    .andExpect(status().isInternalServerError())
                    .andExpect(jsonPath("$.message").value("请选择不超过 50MB 的 Excel/CSV 文件"))
                    .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            assertThat(response).doesNotContain("java.lang.", "AiAgentTabularImportService", "at cn.cordys");
        }
    }
}
