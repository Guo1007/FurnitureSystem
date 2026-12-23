package gcy.system.integration;

import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.util.ReflectionTestUtils;
import org.thymeleaf.TemplateEngine;
import org.thymeleaf.context.IContext;
import org.thymeleaf.exceptions.TemplateInputException;

import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link EmailService} 异常隔离单元测试。
 */
class EmailServiceTest {

    @Test
    void shouldSwallowMailExceptionAndTemplateExceptionWithoutEscapingAsyncMethod() {
        JavaMailSender mailSender = mock(JavaMailSender.class);
        TemplateEngine templateEngine = mock(TemplateEngine.class);
        EmailService service = new EmailService(mailSender, templateEngine);
        ReflectionTestUtils.setField(service, "from", "noreply@example.com");

        when(templateEngine.process(anyString(), any(IContext.class))).thenReturn("<p>ok</p>");
        when(mailSender.createMimeMessage()).thenAnswer(inv -> new MimeMessage(Session.getInstance(new Properties())));
        doThrow(new MailSendException("smtp timeout")).when(mailSender).send(any(MimeMessage.class));
        doThrow(new MailSendException("smtp batch timeout")).when(mailSender).send(any(MimeMessage[].class));

        assertDoesNotThrow(() -> service.sendVerifyCode("user@example.com", "123456", "注册", 5L));
        assertDoesNotThrow(() -> service.sendNotificationBatch(
                List.of("a@example.com", "b@example.com"), "通知", "内容"));

        when(templateEngine.process(anyString(), any(IContext.class)))
                .thenThrow(new TemplateInputException("missing template"));
        assertDoesNotThrow(() -> service.sendNotificationEmail("user@example.com", "标题", "内容"));
    }
}
