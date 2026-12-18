//! Copperbrew's runtime: mod bytecode running in Ristretto, a Java virtual machine written in Rust.
//!
//! This is the first piece of milestone M1. It starts a Ristretto VM with a classpath of jars (mod
//! jars, and on the owner's machine the Minecraft game files), calls static methods, and checks
//! whether each mod's entrypoint classes load and link. Bridges to Horizon come next.

use std::path::PathBuf;
use std::sync::Arc;

pub use ristretto_vm::Value;
use ristretto_vm::{ClassPath, ConfigurationBuilder, VM};

/// What the runtime starts with.
#[derive(Debug, Clone)]
pub struct RuntimeConfig {
    /// Jars and folders on the classpath, in order.
    pub class_path: Vec<PathBuf>,
    /// The Java release whose class library to use (25 for Minecraft 26.x). Ristretto finds it
    /// through `RISTRETTO_JDK_<version>_HOME`, or downloads it.
    pub java_version: String,
    /// Run `Method.invoke` and `Constructor.newInstance` through the VM's native accessors
    /// (`-Djdk.reflect.useNativeAccessorOnly=true`) instead of method handles: about 12 times
    /// faster per call in Ristretto's interpreter, with no method-handle set-up on first use.
    /// Needs Ristretto patch 0009, which makes those accessors check and convert arguments as the
    /// JVM does. Field access is not affected.
    pub native_reflection: bool,
    /// Compile methods on a background thread while the caller keeps interpreting (the default);
    /// `false` compiles on the calling thread, as the JVM's `-Xbatch` does.
    pub background_compile: bool,
    /// Extra system properties, as `-Dname=value` sets them on the JVM.
    pub properties: Vec<(String, String)>,
}

impl RuntimeConfig {
    /// A configuration with the given classpath and Java release, and native reflection on.
    #[must_use]
    pub fn new(class_path: Vec<PathBuf>, java_version: String) -> Self {
        Self {
            class_path,
            java_version,
            native_reflection: true,
            background_compile: true,
            properties: Vec::new(),
        }
    }
}

/// A running VM.
pub struct Runtime {
    vm: Arc<VM>,
}

pub type Error = ristretto_vm::Error;
pub type Result<T> = std::result::Result<T, Error>;

impl Runtime {
    /// Starts a VM with the given classpath.
    ///
    /// # Errors
    /// If the VM cannot start, for example when the Java class library is missing.
    pub async fn start(config: &RuntimeConfig) -> Result<Self> {
        let mut builder = ConfigurationBuilder::new()
            .class_path(ClassPath::from(&config.class_path))
            .java_version(config.java_version.clone())
            .batch_compilation(config.background_compile);
        if config.native_reflection {
            builder = builder.add_system_property("jdk.reflect.useNativeAccessorOnly", "true");
        }
        for (name, value) in &config.properties {
            builder = builder.add_system_property(name, value);
        }
        let configuration = builder.build()?;
        let vm = VM::new(configuration).await?;
        Ok(Self { vm })
    }

    /// Calls a static method, given as `name(descriptor)`, for example `run()Ljava/lang/String;`.
    ///
    /// # Errors
    /// If the class or method is missing, or the method throws.
    pub async fn call_static(&self, class: &str, method: &str, args: &[Value]) -> Result<Value> {
        self.vm.try_invoke(class, method, args).await
    }

    /// Calls a static method returning a `String` and gives the text back.
    ///
    /// # Errors
    /// As `call_static`, or if the result is not a string.
    pub async fn call_static_string(&self, class: &str, method: &str) -> Result<String> {
        let value = self.call_static(class, method, &[] as &[Value]).await?;
        if value.is_null() {
            return Ok("null".to_string());
        }
        Ok(value.as_string()?)
    }

    /// Loads and links a class without running its static initialiser, through
    /// `Class.forName(name, false, systemClassLoader)`. Returns `None` if it links, or the name and
    /// message of the error Java reports (for example the missing class).
    ///
    /// # Errors
    /// If the VM itself fails, rather than the class.
    pub async fn try_link(&self, class: &str) -> Result<Option<String>> {
        let loader = self
            .vm
            .try_invoke(
                "java.lang.ClassLoader",
                "getSystemClassLoader()Ljava/lang/ClassLoader;",
                &[] as &[Value],
            )
            .await?;
        let name = self.java_string(class).await?;
        match self
            .vm
            .try_invoke(
                "java.lang.Class",
                "forName(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;",
                &[name, Value::Int(0), loader],
            )
            .await
        {
            Ok(_) => Ok(None),
            Err(Error::Throwable(throwable)) => Ok(Some(self.describe_throwable(throwable).await)),
            Err(error) => Ok(Some(describe(&error))),
        }
    }

    /// Java's own text for an exception (`Throwable.toString()`, its class and message), with its
    /// cause's when it has one, as in `NoClassDefFoundError: net/fabricmc/api/ModInitializer`.
    async fn describe_throwable(&self, throwable: Value) -> String {
        let text = |value: Value| async move {
            let s = self
                .vm
                .try_invoke(
                    "java.lang.String",
                    "valueOf(Ljava/lang/Object;)Ljava/lang/String;",
                    &[value],
                )
                .await
                .ok()?;
            s.as_string().ok()
        };
        let mut out = text(throwable.clone())
            .await
            .unwrap_or_else(|| "an exception".to_string());
        if let Ok(cause) = self
            .vm
            .try_invoke(
                "java.lang.Throwable",
                "getCause()Ljava/lang/Throwable;",
                &[throwable],
            )
            .await
            && !cause.is_null()
            && let Some(cause_text) = text(cause).await
        {
            out.push_str(" (caused by ");
            out.push_str(&cause_text);
            out.push(')');
        }
        out.chars().take(300).collect()
    }

    /// A Java string. Rust strings passed as arguments become Java strings, so `String.valueOf`
    /// hands one back.
    async fn java_string(&self, s: &str) -> Result<Value> {
        self.vm
            .try_invoke(
                "java.lang.String",
                "valueOf(Ljava/lang/Object;)Ljava/lang/String;",
                &[s],
            )
            .await
    }
}

/// A short description of a failure, with the Java exception's message when there is one.
fn describe(error: &Error) -> String {
    let text = error.to_string();
    text.lines()
        .next()
        .unwrap_or(&text)
        .chars()
        .take(300)
        .collect()
}

/// The entrypoint classes a mod declares: Fabric's `entrypoints` (all kinds) or Forge/NeoForge's
/// mod classes are not listed in metadata, so for those the caller passes classes it found.
pub fn fabric_entrypoints(fabric_mod_json: &str) -> Vec<(String, String)> {
    let Ok(v) = serde_json::from_str::<serde_json::Value>(fabric_mod_json) else {
        return vec![];
    };
    let mut out = vec![];
    if let Some(points) = v["entrypoints"].as_object() {
        for (kind, list) in points {
            for item in list.as_array().into_iter().flatten() {
                let value = item
                    .as_str()
                    .map(str::to_string)
                    .or_else(|| item["value"].as_str().map(str::to_string));
                if let Some(value) = value {
                    // `pkg.Class::field` or `pkg.Class::method` names a member; the class is before `::`.
                    let class = value.split("::").next().unwrap_or(&value).to_string();
                    out.push((kind.clone(), class));
                }
            }
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn entrypoints() {
        let json = r#"{"entrypoints":{"main":["a.B"],"client":[{"adapter":"kotlin","value":"c.D::INSTANCE"}]}}"#;
        let mut e = fabric_entrypoints(json);
        e.sort();
        assert_eq!(
            e,
            vec![
                ("client".into(), "c.D".into()),
                ("main".into(), "a.B".into())
            ]
        );
    }
}
