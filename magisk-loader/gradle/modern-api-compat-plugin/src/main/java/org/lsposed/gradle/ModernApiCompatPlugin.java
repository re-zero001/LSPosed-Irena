package org.lsposed.gradle;

import com.android.build.api.variant.ApplicationAndroidComponentsExtension;
import kotlin.Unit;
import org.gradle.api.Plugin;
import org.gradle.api.Project;

import static com.android.build.api.instrumentation.FramesComputationMode.COMPUTE_FRAMES_FOR_INSTRUMENTED_CLASSES;
import static com.android.build.api.instrumentation.InstrumentationScope.ALL;

public final class ModernApiCompatPlugin implements Plugin<Project> {
    @Override
    public void apply(Project project) {
        project.getPlugins().withId("com.android.application", plugin -> {
            var androidComponents = project.getExtensions()
                    .getByType(ApplicationAndroidComponentsExtension.class);
            androidComponents.onVariants(androidComponents.selector().all(), variant -> {
                variant.getInstrumentation().transformClassesWith(
                        ModernApiCompatClassVisitorFactory.class,
                        ALL,
                        parameters -> Unit.INSTANCE
                );
                variant.getInstrumentation().setAsmFramesComputationMode(
                        COMPUTE_FRAMES_FOR_INSTRUMENTED_CLASSES
                );
                return Unit.INSTANCE;
            });
        });
    }
}
