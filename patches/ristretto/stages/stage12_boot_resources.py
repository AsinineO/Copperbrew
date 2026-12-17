"""Stage 12 (patch 0012): `ClassLoader.getResource` finds the JDK's own class files.

Ristretto's `ModuleBootstrap.boot()` builds the boot layer without calling
`BuiltinClassLoader.loadModule()` for each system module; it registers a module's reference
lazily, the first time `BootLoader.findResource(module, name)` asks for that module. But
`ClassLoader.getResource(name)`, `getResourceAsStream(name)` and `getResources(name)` reach the
boot loader through `BootLoader.findResource(name)` and `findResources(name)`, which look the
resource's package up in the boot loader's map of loaded modules, and that map was still empty:
`ClassLoader.getSystemResource("java/lang/Object.class")` returned null (the JVM returns
`jrt:/java.base/java/lang/Object.class`) until something else touched java.base's resources.
Bytecode libraries read JDK classes this way: javassist's `ClassPool` (inside YUNG's API, through
Reflections) could not find `java.lang.Object`, and Mixin and ASM-based transformers read JDK
class files the same way.

The patch registers the module that holds the resource's package before those two methods run,
as `findResource(module, name)` already did, and leaves the lookup itself to the JDK's code.
"""
import pathlib, sys
root = pathlib.Path(sys.argv[1])

p = root / "ristretto_intrinsics/src/jdk/internal/loader/bootloader.rs"
s = p.read_text()

anchor = '''#[intrinsic_method(
    "jdk/internal/loader/BootLoader.setBootLoaderUnnamedModule0(Ljava/lang/Module;)V",'''
assert s.count(anchor) == 1
s = s.replace(anchor, '''/// The boot layer module that holds a resource's package, as `Resources.toPackageName` finds the
/// package: `None` for a resource outside any package or one in no system module.
fn resource_module<T: Thread + 'static>(thread: &Arc<T>, name: &str) -> Result<Option<String>> {
    // Resources.toPackageName: what comes before the last '/', when something follows it.
    let Some((package, rest)) = name.rsplit_once('/') else {
        return Ok(None);
    };
    if package.is_empty() || rest.is_empty() {
        return Ok(None);
    }
    let vm = thread.vm()?;
    Ok(vm
        .module_system()
        .resolved_configuration()
        .find_module_for_package(package)
        .map(ToString::to_string))
}

/// `ClassLoaders.bootLoader()`, the boot loader's Java object.
async fn boot_loader_object<T: Thread + 'static>(thread: &Arc<T>) -> Result<Value> {
    thread
        .try_invoke(
            "jdk.internal.loader.ClassLoaders",
            "bootLoader()Ljdk/internal/loader/BuiltinClassLoader;",
            &[] as &[Value],
        )
        .await
}

/// `ClassLoaders.bootLoader().findResource(name)`, once the module that holds the resource's
/// package is registered with the boot loader, so `ClassLoader.getResource` finds the JDK's own
/// class files.
#[intrinsic_method(
    "jdk/internal/loader/BootLoader.findResource(Ljava/lang/String;)Ljava/net/URL;",
    GreaterThanOrEqual(JAVA_11)
)]
pub async fn find_resource_by_name<T: Thread + 'static>(
    thread: Arc<T>,
    mut parameters: Parameters,
) -> Result<Option<Value>> {
    let name_value = parameters.pop()?;
    if let Some(module_name) = resource_module(&thread, &name_value.as_string()?)? {
        ensure_boot_module_reference(&thread, &module_name).await?;
    }
    let boot_loader = boot_loader_object(&thread).await?;
    if boot_loader.is_null() {
        return Ok(Some(Value::Object(None)));
    }
    let url = thread
        .try_invoke(
            "jdk.internal.loader.BuiltinClassLoader",
            "findResource(Ljava/lang/String;)Ljava/net/URL;",
            &[boot_loader, name_value],
        )
        .await?;
    Ok(Some(url))
}

/// `ClassLoaders.bootLoader().findResources(name)`, once the module that holds the resource's
/// package is registered with the boot loader.
#[intrinsic_method(
    "jdk/internal/loader/BootLoader.findResources(Ljava/lang/String;)Ljava/util/Enumeration;",
    GreaterThanOrEqual(JAVA_11)
)]
pub async fn find_resources_by_name<T: Thread + 'static>(
    thread: Arc<T>,
    mut parameters: Parameters,
) -> Result<Option<Value>> {
    let name_value = parameters.pop()?;
    if let Some(module_name) = resource_module(&thread, &name_value.as_string()?)? {
        ensure_boot_module_reference(&thread, &module_name).await?;
    }
    let boot_loader = boot_loader_object(&thread).await?;
    if boot_loader.is_null() {
        return thread
            .try_invoke(
                "java.util.Collections",
                "emptyEnumeration()Ljava/util/Enumeration;",
                &[] as &[Value],
            )
            .await
            .map(Some);
    }
    let urls = thread
        .try_invoke(
            "jdk.internal.loader.BuiltinClassLoader",
            "findResources(Ljava/lang/String;)Ljava/util/Enumeration;",
            &[boot_loader, name_value],
        )
        .await?;
    Ok(Some(urls))
}

''' + anchor, 1)

test_anchor = '''#[cfg(test)]
mod tests {
    use super::*;
'''
assert s.count(test_anchor) == 1
s = s.replace(test_anchor, test_anchor + '''
    #[tokio::test]
    async fn test_find_resource_by_name() -> Result<()> {
        let (_vm, thread) = crate::test::thread().await.expect("thread");
        let name = "java/lang/Object.class".to_object(&thread).await?;
        let result = find_resource_by_name(thread, Parameters::new(vec![name])).await?;
        let url = result.expect("url");
        assert!(!url.is_null());
        Ok(())
    }

    #[tokio::test]
    async fn test_resource_module() -> Result<()> {
        let (_vm, thread) = crate::test::thread().await.expect("thread");
        assert_eq!(
            resource_module(&thread, "java/lang/Object.class")?.as_deref(),
            Some("java.base")
        );
        assert_eq!(resource_module(&thread, "Object.class")?, None);
        assert_eq!(resource_module(&thread, "java/lang/")?, None);
        assert_eq!(resource_module(&thread, "no/such/package/X.class")?, None);
        Ok(())
    }
''', 1)
p.write_text(s)
print("stage 12 applied")

# A conformance case for Ristretto's own suite, checked against OpenJDK by its harness.
from conformance_cases import add_case
add_case(root, "api/lang/runtime", "system_resources_from_modules", """
[[case]]
id = "API.LANG.SYSTEM_RESOURCES_FROM_MODULES"
spec = ["lang"]
java = "$jdk21_plus"
evidence = ["Test.java#main"]
expect = "ClassLoader.getResource, getResourceAsStream and getResources find class files of the JDK's modules through the built-in loaders on first use and keep resources of packages that are not open encapsulated."
""")
