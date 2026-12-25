package com.tracewayapp.traceway.app;

import com.tracewayapp.traceway.TracewayApplication;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.security.AccessInterceptor;
import com.tracewayapp.traceway.web.RoutePattern;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import org.springframework.aop.framework.autoproxy.AbstractAutoProxyCreator;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.AutowiredAnnotationBeanPostProcessor;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.support.AbstractBeanDefinition;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.context.annotation.ClassPathBeanDefinitionScanner;
import org.springframework.context.annotation.ConfigurationClassPostProcessor;
import org.springframework.context.annotation.ContextAnnotationAutowireCandidateResolver;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.type.filter.AssignableTypeFilter;
import org.springframework.util.ClassUtils;
import org.springframework.util.ReflectionUtils;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

/**
 * Parts of the server for a test, made from the bean definitions of the server itself. Nothing is started, only what a test
 * asks for is made, and a test can put its own in place of a part.
 */
public final class Parts {
    private static final Map<Storage, DefaultListableBeanFactory> DEFINITIONS = new ConcurrentHashMap<>();
    /** Spring Boot provides it to the server. */
    private static final Validator VALIDATOR = Validation.buildDefaultValidatorFactory().getValidator();

    private final DefaultListableBeanFactory beans = new DefaultListableBeanFactory();

    private Parts(Storage storage) {
        DefaultListableBeanFactory definitions = DEFINITIONS.computeIfAbsent(storage, Parts::scan);
        for (String name : definitions.getBeanDefinitionNames()) {
            BeanDefinition definition = definitions.getBeanDefinition(name);
            beans.registerBeanDefinition(name, ((AbstractBeanDefinition) definition).cloneBeanDefinition());
        }
        beans.setAutowireCandidateResolver(new ContextAnnotationAutowireCandidateResolver());
        AutowiredAnnotationBeanPostProcessor constructors = new AutowiredAnnotationBeanPostProcessor();
        constructors.setBeanFactory(beans);
        beans.addBeanPostProcessor(constructors);
        // Applies the @Transactional methods.
        for (String proxies : beans.getBeanNamesForType(AbstractAutoProxyCreator.class, true, false)) {
            beans.addBeanPostProcessor(beans.getBean(proxies, AbstractAutoProxyCreator.class));
        }
    }

    private static DefaultListableBeanFactory scan(Storage storage) {
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.getEnvironment().getPropertySources()
                    .addFirst(new MapPropertySource("storage", Map.of(Storage.PROPERTY, storage.name())));
            ClassPathBeanDefinitionScanner scanner = new ClassPathBeanDefinitionScanner(context);
            scanner.setIncludeAnnotationConfig(false);
            scanner.addExcludeFilter(new AssignableTypeFilter(TracewayApplication.class));
            scanner.scan(TracewayApplication.class.getPackageName());
            ConfigurationClassPostProcessor configurations = new ConfigurationClassPostProcessor();
            configurations.setEnvironment(context.getEnvironment());
            configurations.setResourceLoader(context);
            configurations.processConfigBeanDefinitions(context.getDefaultListableBeanFactory());
            return context.getDefaultListableBeanFactory();
        }
    }

    public static Parts of(Config config, Db db) {
        return new Parts(config.storage()).with(Config.class, config).with(Db.class, db).with(Validator.class, VALIDATOR)
                .with(ServerOptions.class, new ServerOptions(config, null, "", List.of()));
    }

    /** With the default settings. */
    public static Parts of(Db db) {
        return of(new Config(db.storage(), _ -> ""), db);
    }

    /** The parameters of constructors and bean methods that have no part, or more than one, to go in. */
    List<String> unresolved() {
        List<String> problems = new ArrayList<>();
        for (String name : beans.getBeanDefinitionNames()) {
            Executable maker = maker((RootBeanDefinition) beans.getMergedBeanDefinition(name));
            for (Parameter parameter : maker == null ? new Parameter[0] : maker.getParameters()) {
                if (parameter.getType().getName().startsWith("com.tracewayapp")) {
                    List<String> candidates = List.of(beans.getBeanNamesForType(parameter.getType(), true, false));
                    if (candidates.size() != 1) {
                        problems.add(name + " needs " + parameter.getType().getSimpleName() + ", found " + candidates);
                    }
                }
            }
        }
        return problems;
    }

    /** @param routes such as {@code GET /api/slos/:id} */
    record Endpoint(Class<?> controller, Method method, Set<String> routes) {}

    List<Endpoint> endpoints() {
        List<Endpoint> endpoints = new ArrayList<>();
        for (String name : beans.getBeanNamesForAnnotation(RestController.class)) {
            Class<?> controller = beans.getType(name);
            RequestMapping base = AnnotatedElementUtils.findMergedAnnotation(controller, RequestMapping.class);
            for (Method method : controller.getDeclaredMethods()) {
                RequestMapping mapping = AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class);
                if (mapping != null) {
                    endpoints.add(new Endpoint(controller, method, routes(base, mapping)));
                }
            }
        }
        return endpoints;
    }

    private static Set<String> routes(RequestMapping base, RequestMapping mapping) {
        Set<String> routes = new TreeSet<>();
        for (String prefix : base == null || base.path().length == 0 ? new String[] {""} : base.path()) {
            for (String path : mapping.path().length == 0 ? new String[] {""} : mapping.path()) {
                for (RequestMethod verb : mapping.method()) {
                    routes.add(verb + " " + RoutePattern.named(prefix + path));
                }
            }
        }
        return routes;
    }

    /** The endpoints that do not say who may call them. */
    List<String> unguarded() {
        return endpoints().stream().filter(endpoint -> !AccessInterceptor.hasCredential(endpoint.method())
                && !AccessInterceptor.hasCredential(endpoint.controller()))
                .map(endpoint -> endpoint.controller().getSimpleName() + "." + endpoint.method().getName()).toList();
    }

    private Executable maker(RootBeanDefinition definition) {
        if (definition.getFactoryMethodName() != null) {
            Class<?> configuration = definition.getFactoryBeanName() == null
                    ? ClassUtils.resolveClassName(definition.getBeanClassName(), null) : beans.getType(definition.getFactoryBeanName());
            return Stream.of(ReflectionUtils.getAllDeclaredMethods(configuration))
                    .filter(method -> method.getName().equals(definition.getFactoryMethodName())).findFirst().orElseThrow();
        }
        Constructor<?>[] constructors = ClassUtils.resolveClassName(definition.getBeanClassName(), null).getDeclaredConstructors();
        return Stream.of(constructors).filter(it -> constructors.length == 1 || it.isAnnotationPresent(Autowired.class))
                .findFirst().orElse(null);
    }

    /** Uses this one, which has to come before anything asked for the part it stands in for. */
    public <T> Parts with(Class<T> type, T part) {
        for (String name : beans.getBeanNamesForType(type, true, false)) {
            if (beans.containsSingleton(name)) {
                throw new IllegalStateException(type + " is in use already");
            }
            beans.removeBeanDefinition(name);
        }
        beans.registerSingleton(type.getName(), part);
        return this;
    }

    public Db db() {
        return get(Db.class);
    }

    public <T> T get(Class<T> type) {
        return beans.getBean(type);
    }
}
