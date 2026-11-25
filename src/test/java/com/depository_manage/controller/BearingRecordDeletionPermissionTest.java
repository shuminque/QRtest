package com.depository_manage.controller;

import com.depository_manage.entity.User;
import com.depository_manage.pojo.UserP;
import com.depository_manage.security.bean.UserToken;
import com.depository_manage.service.BearingRecordService;
import com.depository_manage.service.CustomerService;
import com.depository_manage.service.ProductCategoryService;
import com.depository_manage.service.SteelGradeService;
import com.depository_manage.service.SteelSizeService;
import com.depository_manage.service.SteelTypeService;
import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.ModelAndView;
import org.thymeleaf.context.Context;
import org.thymeleaf.spring5.SpringTemplateEngine;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;

import static org.junit.Assert.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@RunWith(Parameterized.class)
public class BearingRecordDeletionPermissionTest {
    private static final SpringTemplateEngine TEMPLATE_ENGINE = new SpringTemplateEngine();

    @BeforeClass
    public static void configureTemplateEngine() {
        ClassLoaderTemplateResolver resolver = new ClassLoaderTemplateResolver();
        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setCharacterEncoding("UTF-8");
        TEMPLATE_ENGINE.setTemplateResolver(resolver);
    }

    @Parameterized.Parameters(name = "{0}")
    public static Object[][] roles() {
        return new Object[][]{
                {"系统管理员", true},
                {"仓管员", false},
                {"审核人", false},
                {"仅查看", false},
                {null, false}
        };
    }

    private final String authority;
    private final boolean canDelete;

    public BearingRecordDeletionPermissionTest(String authority, boolean canDelete) {
        this.authority = authority;
        this.canDelete = canDelete;
    }

    @Test
    public void restrictsDeleteButtonAndEndpointToSystemAdministrators() throws Exception {
        UserToken userToken = null;
        if (authority != null) {
            User user = new User();
            user.setAuthority(authority);
            userToken = new UserToken(null, "test", null, null, 0, new UserP(user));
        }

        PageController pageController = new PageController();
        ReflectionTestUtils.setField(pageController, "productCategoryService", mock(ProductCategoryService.class));
        ReflectionTestUtils.setField(pageController, "steelGradeService", mock(SteelGradeService.class));
        ReflectionTestUtils.setField(pageController, "steelTypeService", mock(SteelTypeService.class));
        ReflectionTestUtils.setField(pageController, "customerService", mock(CustomerService.class));
        ReflectionTestUtils.setField(pageController, "steelSizeService", mock(SteelSizeService.class));
        ModelAndView view = pageController.InquireAll(userToken);
        Context context = new Context();
        context.setVariables(view.getModel());
        String page = TEMPLATE_ENGINE.process(view.getViewName(), context);
        assertEquals(canDelete, page.contains("lay-event=\"delete\""));

        BearingRecordService recordService = mock(BearingRecordService.class);
        BearingRecordController controller = new BearingRecordController();
        ReflectionTestUtils.setField(controller, "bearingRecordService", recordService);
        MockHttpServletRequestBuilder request = delete("/bearingRecords/delete/{id}", 42);
        if (userToken != null) {
            request.requestAttr("userToken", userToken);
        }
        MockMvcBuilders.standaloneSetup(controller).build().perform(request)
                .andExpect(canDelete ? status().isOk() : status().isForbidden());
        if (canDelete) {
            verify(recordService).deleteBearingRecordById(42);
        } else {
            verifyNoInteractions(recordService);
        }
    }
}
