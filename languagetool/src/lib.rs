//! LanguageTool: grammar, punctuation, and style from a LanguageTool server, the public one, Premium, or
//! the user's own. Each paragraph's matches are cached by its text, so a scene opened again is not
//! sent again, which matters under the free service's limit of 20 requests a minute.

mod check;

use check::{Issue, Options};
use hammer::diagnose::{Reply, Request};
use hammer::server::languagetool::{self, CheckResponse};

/// In every cache key, so a change to what is cached leaves the old values unread.
const CACHE_VERSION: u32 = 1;

/// FNV-1a: cache keys carry a paragraph's hash rather than its text.
fn hash(text: &str) -> u64 {
    text.bytes().fold(0xcbf29ce484222325, |hash, byte| (hash ^ byte as u64).wrapping_mul(0x100000001b3))
}

fn cache_key(options: &Options, language: &str, paragraph: &str) -> String {
    format!("v{CACHE_VERSION}:{}:{language}:{:016x}:{}", options.fingerprint(), hash(paragraph), paragraph.len())
}

fn send(options: &Options, language: &str, text: &str) -> hammer::Result<CheckResponse> {
    let Some(endpoint) = options.endpoint() else {
        return languagetool::check(&options.request(language, text)).map_err(|error| check::hammer_failure(&error).into());
    };
    let body = options.form(language, text);
    let headers = [("Content-Type", "application/x-www-form-urlencoded"), ("Accept", "application/json")];
    let response = hammer::http::request("POST", &endpoint, &headers, Some(body.as_bytes()))?;
    match response.status {
        200..300 => Ok(serde_json::from_slice(&response.body)?),
        status => Err(check::failure(&options.service, status, &response.body).into()),
    }
}

fn cached(key: &str) -> Option<Vec<Issue>> {
    hammer::cache_get(key).and_then(|it| serde_json::from_slice(&it).ok())
}

/// What to send of a paragraph the cache lacks. The editor asks again at each pause in typing, so while
/// the writer types the last sentence of a lone paragraph, only the sentences before it are checked.
/// The same text asked again, as when the scene is opened again with that sentence unfinished, is
/// checked whole.
fn to_send<'a>(options: &Options, language: &str, paragraph: &'a str, alone: bool) -> &'a str {
    let Some(finished) = check::finished_part(paragraph).filter(|_| alone) else { return paragraph };
    let asked = format!("asked:{}", cache_key(options, language, paragraph));
    if hammer::cache_get(&asked).is_some() {
        return paragraph;
    }
    hammer::cache_set(&asked, b"1");
    finished
}

fn check(request: &Request) -> hammer::Result<Reply> {
    let options = Options::from_settings(&request.settings)?;
    let language = check::language(request.language.as_deref());
    let alone = request.paragraphs.iter().filter(|it| !it.trim().is_empty()).count() == 1;
    let mut found: Vec<Option<Vec<Issue>>> = Vec::with_capacity(request.paragraphs.len());
    // The text each paragraph is checked as, its own or the start of it.
    let mut sent: Vec<&str> = request.paragraphs.iter().map(String::as_str).collect();
    let mut pending = Vec::new();
    for (index, paragraph) in request.paragraphs.iter().enumerate() {
        let issues = match paragraph.trim().is_empty() {
            true => Some(Vec::new()),
            false => cached(&cache_key(&options, language, paragraph)).or_else(|| {
                sent[index] = to_send(&options, language, paragraph, alone);
                (sent[index].len() < paragraph.len()).then(|| cached(&cache_key(&options, language, sent[index]))).flatten()
            }),
        };
        if issues.is_none() {
            pending.push((index, sent[index]));
        }
        found.push(issues);
    }
    // Each batch's results are cached as they come, so a failure part way costs only the rest.
    for batch in check::batches(&pending, options.batch_limit()) {
        let response = match send(&options, language, &batch.text) {
            Ok(response) => response,
            Err(error) => {
                let earlier = |text: &str| cached(&cache_key(&options, language, text));
                if !check::fill_from_finished_parts(&mut found, &request.paragraphs, earlier) {
                    return Err(error);
                }
                hammer::log::warn(&format!("{error}; showing what was found before the last sentence"));
                break;
            }
        };
        for (part, issues) in batch.parts.iter().zip(check::issues(&batch, &sent, &response)) {
            hammer::cache_set(&cache_key(&options, language, sent[part.paragraph]), &serde_json::to_vec(&issues)?);
            found[part.paragraph] = Some(issues);
        }
    }
    let mut reply = Reply::default();
    for (index, issues) in found.iter().enumerate() {
        for issue in issues.iter().flatten().filter(|it| options.style || !it.suggestion) {
            reply.diagnostics.push(issue.diagnostic(index, &request.paragraphs[index]));
        }
    }
    Ok(reply)
}

#[unsafe(no_mangle)]
pub extern "C" fn diagnose() -> i32 {
    hammer::run(|| {
        let request: Request = hammer::input_json()?;
        let reply = check(&request).inspect_err(|error| hammer::log::warn(&error.to_string()))?;
        Ok(serde_json::to_vec(&reply)?)
    })
}
