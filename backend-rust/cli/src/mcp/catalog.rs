//! What the server answers from the binary alone: tools, prompts, skills and documents. The texts
//! differ between the read and write editions, and between Traceway Cloud and other instances.
use serde::Deserialize;
use serde_json::{Value, value::RawValue};
use std::{collections::HashMap, sync::LazyLock};

static CATALOG: LazyLock<Catalog> = LazyLock::new(|| {
    let packed = &include_bytes!("../catalog.json.gz")[..];
    serde_json::from_reader(flate2::read::GzDecoder::new(packed)).expect("the embedded MCP catalog")
});

#[derive(Deserialize)]
#[serde(rename_all = "kebab-case")]
struct Catalog {
    read_self: Edition,
    read_cloud: Edition,
    write_self: Edition,
    write_cloud: Edition,
    /// The tools that are operations of the command line too, as `resource/action`.
    operations: HashMap<String, String>,
}

#[derive(Deserialize)]
#[serde(try_from = "Texts")]
pub struct Edition {
    pub initialize: Value,
    /// The answers of the methods that take no parameters.
    pub lists: HashMap<&'static str, Box<RawValue>>,
    pub tools: Vec<Tool>,
    pub prompts: Vec<Prompt>,
    pub skills: HashMap<String, Json>,
    pub documents: HashMap<String, Json>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Tool {
    pub name: String,
    pub input_schema: Value,
}

#[derive(Deserialize)]
pub struct Prompt {
    pub name: String,
    pub arguments: Vec<Argument>,
    /// The answer, with [`PLACEHOLDER`] where the argument goes.
    #[serde(skip)]
    pub template: String,
}

#[derive(Deserialize)]
pub struct Argument {
    pub name: String,
    #[serde(default)]
    pub required: bool,
}

/// An answer, which the catalog holds as text.
#[derive(Deserialize)]
#[serde(try_from = "String")]
pub struct Json(pub Box<RawValue>);

impl TryFrom<String> for Json {
    type Error = serde_json::Error;
    fn try_from(text: String) -> Result<Self, Self::Error> {
        RawValue::from_string(text).map(Self)
    }
}

pub const PLACEHOLDER: &str = "__MCP_AGENT_ARGUMENT__";

/// An edition as the catalog stores it.
#[derive(Deserialize)]
struct Texts {
    initialize: String,
    #[serde(rename = "tools/list")]
    tools: String,
    #[serde(rename = "prompts/list")]
    prompt_list: String,
    #[serde(rename = "skills/list")]
    skill_list: String,
    #[serde(rename = "resources/list")]
    resources: String,
    #[serde(rename = "resources/templates/list")]
    templates: String,
    prompts: HashMap<String, String>,
    skills: HashMap<String, Json>,
    documents: HashMap<String, Json>,
}

impl TryFrom<Texts> for Edition {
    type Error = serde_json::Error;
    fn try_from(mut texts: Texts) -> Result<Self, Self::Error> {
        #[derive(Deserialize)]
        struct Tools {
            tools: Vec<Tool>,
        }
        #[derive(Deserialize)]
        struct Prompts {
            prompts: Vec<Prompt>,
        }
        let Tools { tools } = serde_json::from_str(&texts.tools)?;
        let Prompts { mut prompts } = serde_json::from_str(&texts.prompt_list)?;
        for prompt in &mut prompts {
            prompt.template = texts.prompts.remove(&prompt.name).unwrap_or_default();
        }
        let lists = [
            ("tools/list", texts.tools),
            ("prompts/list", texts.prompt_list),
            ("skills/list", texts.skill_list),
            ("resources/list", texts.resources),
            ("resources/templates/list", texts.templates),
        ];
        Ok(Self {
            initialize: serde_json::from_str(&texts.initialize)?,
            lists: lists
                .into_iter()
                .map(|(method, text)| Ok((method, RawValue::from_string(text)?)))
                .collect::<Result<_, Self::Error>>()?,
            tools,
            prompts,
            skills: texts.skills,
            documents: texts.documents,
        })
    }
}

pub fn edition(write: bool, cloud: bool) -> &'static Edition {
    match (write, cloud) {
        (false, false) => &CATALOG.read_self,
        (false, true) => &CATALOG.read_cloud,
        (true, false) => &CATALOG.write_self,
        (true, true) => &CATALOG.write_cloud,
    }
}

/// The operation behind a tool.
pub fn operation(tool: &str) -> Option<&'static str> {
    CATALOG.operations.get(tool).map(String::as_str)
}
