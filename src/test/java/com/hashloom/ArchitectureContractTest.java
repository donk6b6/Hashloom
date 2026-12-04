package com.hashloom;

import com.hashloom.service.AITaskScheduler;
import com.hashloom.service.DisplayHelper;
import com.hashloom.service.ImageImport;
import com.hashloom.service.Modifier4IMG;
import com.hashloom.service.Search;
import com.hashloom.service.Setting;
import com.hashloom.service.Sort;
import com.hashloom.service.StartupService;
import com.hashloom.service.TagUpdate;
import com.hashloom.service.impl.AITaskSchedulerImpl;
import com.hashloom.service.impl.DisplayHelperImpl;
import com.hashloom.service.impl.ImageImportImpl;
import com.hashloom.service.impl.Modifier4IMGImpl;
import com.hashloom.service.impl.SearchImpl;
import com.hashloom.service.impl.SettingImpl;
import com.hashloom.service.impl.SortImpl;
import com.hashloom.service.impl.StartupServiceImpl;
import com.hashloom.service.impl.TagUpdateImpl;
import com.hashloom.state.AIStatusState;
import com.hashloom.ui.controller.AddTagController;
import com.hashloom.ui.controller.CPUController;
import com.hashloom.ui.controller.ChosenNoneController;
import com.hashloom.ui.controller.EmptyController;
import com.hashloom.ui.controller.GuidanceController;
import com.hashloom.ui.controller.Modifier4IMGController;
import com.hashloom.ui.controller.SearchController;
import com.hashloom.ui.controller.SettingController;
import com.hashloom.ui.controller.SortedController;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 複核階段 4-3 全系統真實接線、Mock Stub 完全清除與 architecture.md 分層依賴邊界。
 */
class ArchitectureContractTest {

    private static final Map<Class<?>, Set<Class<?>>> ALLOWED_CONTROLLER_DEPENDENCIES = Map.of(
            GuidanceController.class, Set.of(Setting.class),
            SettingController.class, Set.of(Setting.class),
            EmptyController.class, Set.of(),
            SortedController.class, Set.of(Sort.class, DisplayHelper.class, AIStatusState.class),
            AddTagController.class, Set.of(ImageImport.class, TagUpdate.class, AITaskScheduler.class),
            SearchController.class, Set.of(Search.class),
            Modifier4IMGController.class, Set.of(Modifier4IMG.class),
            ChosenNoneController.class, Set.of(),
            CPUController.class, Set.of()
    );

    private static final Set<String> REQUIRED_RESOURCES = Set.of(
            "/com/hashloom/css/app.css",
            "/com/hashloom/fxml/Guidance.fxml",
            "/com/hashloom/fxml/Empty.fxml",
            "/com/hashloom/fxml/Setting.fxml",
            "/com/hashloom/fxml/Sorted.fxml",
            "/com/hashloom/fxml/AddTag.fxml",
            "/com/hashloom/fxml/Search.fxml",
            "/com/hashloom/fxml/Modifier4IMG.fxml",
            "/com/hashloom/fxml/ChosenNone.fxml",
            "/com/hashloom/fxml/CPU.fxml"
    );

    private static final List<String> REMOVED_MOCK_CLASS_NAMES = List.of(
            "com.hashloom.service.mock.MockAITaskScheduler",
            "com.hashloom.service.mock.MockDataStore",
            "com.hashloom.service.mock.MockDisplayHelper",
            "com.hashloom.service.mock.MockImageImport",
            "com.hashloom.service.mock.MockModifier4IMG",
            "com.hashloom.service.mock.MockScenario",
            "com.hashloom.service.mock.MockSearch",
            "com.hashloom.service.mock.MockSetting",
            "com.hashloom.service.mock.MockSort",
            "com.hashloom.service.mock.MockStartupService",
            "com.hashloom.service.mock.MockTagUpdate"
    );

    @Test
    void controllersStrictlyRespectArchitectureDependencyBoundaries() {
        for (Map.Entry<Class<?>, Set<Class<?>>> entry : ALLOWED_CONTROLLER_DEPENDENCIES.entrySet()) {
            Class<?> controllerClass = entry.getKey();
            Set<Class<?>> allowedServices = entry.getValue();

            for (Field field : controllerClass.getDeclaredFields()) {
                assertTypeAllowed(controllerClass, field.getType(), allowedServices, "field " + field.getName());
            }
            for (Constructor<?> ctor : controllerClass.getDeclaredConstructors()) {
                for (Class<?> paramType : ctor.getParameterTypes()) {
                    assertTypeAllowed(controllerClass, paramType, allowedServices, "ctor param");
                }
            }
            for (Method method : controllerClass.getDeclaredMethods()) {
                assertTypeAllowed(controllerClass, method.getReturnType(), allowedServices, "return of " + method.getName());
                for (Class<?> paramType : method.getParameterTypes()) {
                    assertTypeAllowed(controllerClass, paramType, allowedServices, "param of " + method.getName());
                }
            }
        }
    }

    @Test
    void mainEntryHasNoDirectRepositorySqlOrMockDependencies() {
        for (Field field : Main.class.getDeclaredFields()) {
            String typeName = field.getType().getName();
            assertFalse(typeName.startsWith("com.hashloom.repository.") || typeName.startsWith("java.sql."),
                    "Main 不可直接持有 Repository 或 SQL 欄位：" + field.getName());
            assertFalse(typeName.startsWith("com.hashloom.service.mock."),
                    "Main 不可持有任何 Mock 欄位：" + field.getName());
        }
        for (Method method : Main.class.getDeclaredMethods()) {
            String returnName = method.getReturnType().getName();
            assertFalse(returnName.startsWith("com.hashloom.repository.") || returnName.startsWith("java.sql."),
                    "Main 方法不可回傳 Repository 或 SQL 型別：" + method.getName());
            assertFalse(returnName.startsWith("com.hashloom.service.mock."),
                    "Main 方法不可回傳 Mock 型別：" + method.getName());
            for (Class<?> param : method.getParameterTypes()) {
                String paramName = param.getName();
                assertFalse(paramName.startsWith("com.hashloom.repository.") || paramName.startsWith("java.sql."),
                        "Main 方法參數不可依賴 Repository 或 SQL 型別：" + method.getName());
                assertFalse(paramName.startsWith("com.hashloom.service.mock."),
                        "Main 方法參數不可依賴 Mock 型別：" + method.getName());
            }
        }
    }

    @Test
    void allServiceInterfacesAreImplementedByRealServicesAndAllMockStubsAreRemoved() {
        Map<Class<?>, Class<?>> contractToRealImpl = Map.of(
                Setting.class, SettingImpl.class,
                StartupService.class, StartupServiceImpl.class,
                Sort.class, SortImpl.class,
                DisplayHelper.class, DisplayHelperImpl.class,
                ImageImport.class, ImageImportImpl.class,
                TagUpdate.class, TagUpdateImpl.class,
                AITaskScheduler.class, AITaskSchedulerImpl.class,
                Search.class, SearchImpl.class,
                Modifier4IMG.class, Modifier4IMGImpl.class
        );

        for (Map.Entry<Class<?>, Class<?>> entry : contractToRealImpl.entrySet()) {
            Class<?> contract = entry.getKey();
            Class<?> realImpl = entry.getValue();
            assertTrue(contract.isInterface(), contract.getSimpleName() + " 必須為純介面");
            assertTrue(Modifier.isPublic(contract.getModifiers()));
            assertTrue(contract.isAssignableFrom(realImpl),
                    realImpl.getSimpleName() + " 必須實作 " + contract.getSimpleName());
        }

        Path mockSourceDir = Paths.get("src", "main", "java", "com", "hashloom", "service", "mock");
        assertFalse(Files.exists(mockSourceDir), "src/main/java/com/hashloom/service/mock 目錄必須已完全移除");

        for (String removedMockClass : REMOVED_MOCK_CLASS_NAMES) {
            assertThrows(ClassNotFoundException.class, () -> Class.forName(removedMockClass),
                    "殘留 Mock Stub 類別必須已移除：" + removedMockClass);
        }
    }

    @Test
    void allFxmlAndCssResourcesExistOnClasspath() {
        for (String resourcePath : REQUIRED_RESOURCES) {
            URL url = ArchitectureContractTest.class.getResource(resourcePath);
            assertNotNull(url, "缺少必要資源檔：" + resourcePath);
        }
    }

    @Test
    void serviceContractsExposeArchitectureV2MethodsAndCleanBoundaries() throws Exception {
        assertNotNull(TagUpdate.class.getMethod("initDefaultTags"));
        assertNotNull(Sort.class.getMethod("isLibraryEmpty"));
        assertNotNull(Sort.class.getMethod("getSortedImagesByHashes", java.util.Collection.class, com.hashloom.model.SortMode.class));
        assertNotNull(ImageImport.class.getMethod("countSupportedImages", String.class, com.hashloom.model.ScanScope.class));
        assertNotNull(ImageImport.class.getMethod("importFolder", String.class, com.hashloom.model.ScanScope.class));
        assertNotNull(ImageImport.class.getMethod("importFiles", java.util.List.class));
        assertNotNull(StartupService.class.getMethod("runStartupScanAsync"));

        assertFalse(hasDeclaredMethod(StartupService.class, "isDatabaseEmpty"),
                "StartupService 不應暴露前台空值檢查方法，應統一由 Sort.isLibraryEmpty() 負責");
        assertFalse(hasDeclaredMethod(ImageImport.class, "isDatabaseEmpty"),
                "ImageImport 不應暴露前台空值檢查方法，應統一由 Sort.isLibraryEmpty() 負責");
    }

    private static boolean hasDeclaredMethod(Class<?> type, String methodName) {
        for (Method method : type.getDeclaredMethods()) {
            if (method.getName().equals(methodName)) {
                return true;
            }
        }
        return false;
    }

    private static void assertTypeAllowed(
            Class<?> controllerClass,
            Class<?> referencedType,
            Set<Class<?>> allowedServices,
            String context) {
        String name = referencedType.getName();
        assertTrue(!name.startsWith("com.hashloom.service.mock."),
                controllerClass.getSimpleName() + " 不可依賴 Mock 類別（" + context + ": " + name + "）");
        assertTrue(!name.startsWith("com.hashloom.repository.") && !name.startsWith("java.sql."),
                controllerClass.getSimpleName() + " 嚴禁依賴 Repository 或 SQL（" + context + ": " + name + "）");

        if (name.startsWith("com.hashloom.service.") || referencedType == AIStatusState.class) {
            assertTrue(allowedServices.contains(referencedType),
                    controllerClass.getSimpleName() + " 違反 architecture.md 依賴邊界，不得依賴 "
                            + referencedType.getSimpleName() + "（" + context + "）");
        }
    }
}
