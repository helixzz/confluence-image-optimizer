package com.helixzz.confluence.imgopt.config;

import com.atlassian.confluence.pages.AttachmentManager;
import com.atlassian.confluence.security.PermissionManager;
import com.atlassian.confluence.setup.BootstrapManager;
import com.atlassian.plugins.osgi.javaconfig.OsgiServices;
import com.atlassian.plugins.osgi.javaconfig.configs.beans.ModuleFactoryBean;
import com.atlassian.sal.api.pluginsettings.PluginSettingsFactory;
import com.atlassian.sal.api.transaction.TransactionTemplate;
import com.atlassian.sal.api.user.UserManager;
import com.helixzz.confluence.imgopt.core.ImageHeaderInspector;
import com.helixzz.confluence.imgopt.core.PreviewCacheService;
import com.helixzz.confluence.imgopt.core.UploadCompressionService;
import com.helixzz.confluence.imgopt.core.VipsImageProcessor;
import com.helixzz.confluence.imgopt.filter.HtmlImageRewriter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import java.io.File;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Spring Java Configuration for Confluence Image Optimizer (Platform 7 / Confluence 9.5.2).
 */
@Configuration
@Import({ModuleFactoryBean.class})
public class PluginSpringConfig {

    @Bean
    public AttachmentManager attachmentManager() {
        return OsgiServices.importOsgiService(AttachmentManager.class);
    }

    @Bean
    public PermissionManager permissionManager() {
        return OsgiServices.importOsgiService(PermissionManager.class);
    }

    @Bean
    public PluginSettingsFactory pluginSettingsFactory() {
        return OsgiServices.importOsgiService(PluginSettingsFactory.class);
    }

    @Bean
    public TransactionTemplate transactionTemplate() {
        return OsgiServices.importOsgiService(TransactionTemplate.class);
    }

    @Bean
    public UserManager salUserManager() {
        return OsgiServices.importOsgiService(UserManager.class);
    }

    @Bean
    public BootstrapManager bootstrapManager() {
        return OsgiServices.importOsgiService(BootstrapManager.class);
    }

    @Bean
    public OptimizerSettingsService optimizerSettingsService(
            PluginSettingsFactory pluginSettingsFactory,
            TransactionTemplate transactionTemplate) {
        return new OptimizerSettingsService(pluginSettingsFactory, transactionTemplate);
    }

    @Bean
    public ImageHeaderInspector imageHeaderInspector() {
        return new ImageHeaderInspector();
    }

    @Bean
    public Path pluginDataDir(BootstrapManager bootstrapManager) {
        try {
            File localHome = bootstrapManager.getLocalHome();
            if (localHome != null && localHome.isDirectory()) {
                return localHome.toPath().resolve("image-optimizer");
            }
        } catch (Exception ignored) {
            // fallback below
        }
        String homeProp = System.getProperty("confluence.home");
        if (homeProp != null && !homeProp.isBlank()) {
            return Paths.get(homeProp, "image-optimizer");
        }
        return Paths.get(System.getProperty("java.io.tmpdir"), "confluence-image-optimizer");
    }

    @Bean
    public VipsImageProcessor vipsImageProcessor(Path pluginDataDir, OptimizerSettingsService settingsService) {
        return new VipsImageProcessor(pluginDataDir.resolve("work"), settingsService);
    }

    @Bean
    public PreviewCacheService previewCacheService(Path pluginDataDir, OptimizerSettingsService settingsService) {
        return new PreviewCacheService(pluginDataDir.resolve("preview-cache"), settingsService);
    }

    @Bean
    public UploadCompressionService uploadCompressionService(
            ImageHeaderInspector inspector,
            VipsImageProcessor vipsProcessor,
            OptimizerSettingsService settingsService) {
        return new UploadCompressionService(inspector, vipsProcessor, settingsService);
    }

    @Bean
    public HtmlImageRewriter htmlImageRewriter() {
        return new HtmlImageRewriter();
    }
}
