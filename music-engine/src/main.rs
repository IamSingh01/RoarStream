use std::collections::{HashMap, HashSet};
use std::io::{self, Read};

#[derive(Clone, Debug)]
struct Candidate {
    index: usize,
    title: String,
    artist: String,
    url: String,
    source_weight: f64,
}

#[derive(Default)]
struct Profile {
    artist_affinity: HashMap<String, f64>,
    liked_artists: HashSet<String>,
    blocked_artists: HashSet<String>,
    recently_played: HashMap<String, (u32, i64)>,
    seed_artist: String,
    seed_title: String,
}

fn clean(value: &str) -> String {
    value.trim().to_lowercase()
}

fn words(value: &str) -> HashSet<String> {
    value.to_lowercase()
        .split(|c: char| !c.is_alphanumeric())
        .filter(|part| part.len() > 1)
        .map(str::to_owned)
        .collect()
}

fn overlap(left: &str, right: &str) -> f64 {
    let a = words(left);
    let b = words(right);
    if a.is_empty() || b.is_empty() { return 0.0; }
    let common = a.intersection(&b).count() as f64;
    common / (a.len() + b.len() - common).max(1.0)
}

fn parse(input: &str) -> (Profile, Vec<Candidate>, usize) {
    let mut profile = Profile::default();
    let mut candidates = Vec::new();
    let mut limit = 16usize;

    for line in input.lines() {
        let fields: Vec<&str> = line.split('\t').collect();
        match fields.first().copied().unwrap_or("") {
            "limit" if fields.len() > 1 => limit = fields[1].parse().unwrap_or(16).clamp(1, 80),
            "seed" if fields.len() > 2 => {
                profile.seed_artist = clean(fields[1]);
                profile.seed_title = fields[2].to_lowercase();
            }
            "history" if fields.len() > 4 => {
                let url = fields[1].to_owned();
                let artist = clean(fields[2]);
                let count: u32 = fields[3].parse().unwrap_or(1).min(100);
                let played_at: i64 = fields[4].parse().unwrap_or(0);
                if !artist.is_empty() {
                    *profile.artist_affinity.entry(artist).or_insert(0.0) += (count as f64).sqrt() * 5.0;
                }
                profile.recently_played.insert(url, (count, played_at));
            }
            "liked" if fields.len() > 1 => { profile.liked_artists.insert(clean(fields[1])); }
            "blocked" if fields.len() > 1 => { profile.blocked_artists.insert(clean(fields[1])); }
            "candidate" if fields.len() > 5 => {
                candidates.push(Candidate {
                    index: fields[1].parse().unwrap_or(0),
                    artist: fields[2].to_owned(),
                    title: fields[3].to_owned(),
                    url: fields[4].to_owned(),
                    source_weight: fields[5].parse::<f64>().unwrap_or(50.0).clamp(0.0, 100.0),
                });
            }
            _ => {}
        }
    }
    (profile, candidates, limit)
}

fn base_score(candidate: &Candidate, profile: &Profile, now: i64) -> f64 {
    let artist = clean(&candidate.artist);
    if artist.is_empty() || profile.blocked_artists.contains(&artist) { return f64::NEG_INFINITY; }

    let mut score = candidate.source_weight * 0.28;
    if artist == profile.seed_artist && !artist.is_empty() { score += 24.0; }
    if profile.liked_artists.contains(&artist) { score += 27.0; }
    score += profile.artist_affinity.get(&artist).copied().unwrap_or(0.0).min(32.0);
    score += overlap(&candidate.title, &profile.seed_title) * 18.0;

    if let Some((plays, played_at)) = profile.recently_played.get(&candidate.url) {
        let age_days = ((now - *played_at).max(0) as f64) / 86_400_000.0;
        score -= if age_days < 2.0 { 65.0 } else if age_days < 7.0 { 42.0 } else if age_days < 30.0 { 18.0 } else { 5.0 };
        score -= (*plays as f64).min(10.0);
    } else {
        score += 5.0;
    }
    score
}

fn main() {
    let mut input = String::new();
    if io::stdin().read_to_string(&mut input).is_err() { return; }
    let (profile, candidates, limit) = parse(&input);
    let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as i64).unwrap_or(0);

    let mut remaining: Vec<(Candidate, f64)> = candidates.into_iter()
        .map(|c| { let score = base_score(&c, &profile, now); (c, score) })
        .filter(|(_, score)| score.is_finite())
        .collect();
    let mut chosen: Vec<usize> = Vec::new();
    let mut artist_counts: HashMap<String, usize> = HashMap::new();

    while chosen.len() < limit && !remaining.is_empty() {
        let mut best_position: Option<usize> = None;
        let mut best_score = f64::NEG_INFINITY;
        for (position, (candidate, base)) in remaining.iter().enumerate() {
            let artist = clean(&candidate.artist);
            let count = artist_counts.get(&artist).copied().unwrap_or(0);
            if count >= 3 { continue; }
            let diversity_penalty = count as f64 * 11.0;
            let score = *base - diversity_penalty;
            if score > best_score {
                best_score = score;
                best_position = Some(position);
            }
        }
        let Some(position) = best_position else { break; };
        let (candidate, _) = remaining.remove(position);
        *artist_counts.entry(clean(&candidate.artist)).or_insert(0) += 1;
        chosen.push(candidate.index);
    }

    println!("{}", chosen.iter().map(usize::to_string).collect::<Vec<_>>().join(","));
}
