use super::*;
use sdk::Plugin;

const PLAYBACK: &str = r#"[
      {"progress": 25.5, "paused_at": "2026-10-20T22:01:32.000Z", "id": 13, "type": "movie",
       "movie": {"title": "Charade", "year": 1963, "runtime": 113, "ids": {"trakt": 100, "slug": "charade-1963"},
                 "images": {"fanart": ["walter.trakt.tv/images/movies/000/000/100/fanarts/medium/a.jpg"], "poster": ["walter.trakt.tv/images/movies/000/000/100/posters/thumb/p.jpg"]}}},
      {"progress": 60, "paused_at": "2026-10-21T20:00:00.000Z", "id": 14, "type": "episode",
       "episode": {"season": 2, "number": 4, "title": "Honeydew", "runtime": 30, "ids": {"trakt": 555}, "images": {"screenshot": ["walter.trakt.tv/images/episodes/000/000/555/screenshots/medium/s.jpg"]}},
       "show": {"title": "The Bear", "year": 2022, "ids": {"trakt": 1390}, "images": {"poster": ["walter.trakt.tv/images/shows/000/001/390/posters/thumb/p.jpg"]}}},
      {"progress": 10, "type": "podcast"}
    ]"#;

#[test]
fn paused_playback_becomes_resume_points() {
    let list: Vec<Playback> = serde_json::from_str(PLAYBACK).unwrap();
    let open = |_: &str, _: &Ids, _: Option<(u32, u32)>, t: &str| Action::search(t);
    let items: Vec<Item> = list.iter().filter_map(|p| resume_item(p, &open)).collect();
    assert_eq!(items.len(), 2);
    let movie = &items[0];
    assert_eq!(movie.id, "resume:movie:100");
    assert_eq!(movie.kind, ItemKind::Resume);
    assert_eq!(movie.progress, Some(0.255));
    assert_eq!(movie.duration_ms, Some(113 * 60_000));
    assert_eq!(movie.position_ms, Some((113.0 * 60_000.0 * 0.255) as i64));
    assert_eq!(movie.last_used_ms, parse_iso8601("2026-10-20T22:01:32.000Z"));
    assert_eq!(movie.thumbnail.as_deref(), Some("https://walter.trakt.tv/images/movies/000/000/100/fanarts/medium/a.jpg"));
    assert_eq!(movie.action.search.as_deref(), Some("Charade"));
    let ep = &items[1];
    assert_eq!(ep.title, "The Bear");
    assert_eq!(ep.subtitle.as_deref(), Some("Honeydew"));
    assert_eq!((ep.season.as_deref(), ep.episode.as_deref()), (Some("2"), Some("4")));
    assert!(ep.thumbnail.as_deref().unwrap().contains("screenshots"));
    assert!(ep.poster.as_deref().unwrap().contains("posters"));
}

#[test]
fn the_next_episode_and_the_watchlist_fill_their_rows() {
    let w: Watched = serde_json::from_str(r#"{"plays": 56, "last_watched_at": "2026-10-19T09:00:00.000Z", "show": {"title": "Severance", "year": 2022, "ids": {"trakt": 7}, "images": {"fanart": ["walter.trakt.tv/f.jpg"]}}}"#).unwrap();
    let p: Progress = serde_json::from_str(r#"{"aired": 19, "completed": 12, "next_episode": {"season": 2, "number": 3, "title": "Who Is Alive?", "ids": {"trakt": 9}}}"#).unwrap();
    let open = |_: &str, _: &Ids, _: Option<(u32, u32)>, t: &str| tv_search_action(t);
    let item = up_next_item(&w, p.next_episode.as_ref(), 5, &open).unwrap();
    assert_eq!(item.row.as_deref(), Some("upnext"));
    assert_eq!(item.subtitle.as_deref(), Some("Who Is Alive?"));
    assert_eq!(item.thumbnail.as_deref(), Some("https://walter.trakt.tv/f.jpg"));
    assert_eq!(item.action.view.as_deref(), Some("intent:#Intent;action=android.search.action.GLOBAL_SEARCH;S.query=Severance;end"));
    let done: Progress = serde_json::from_str(r#"{"aired": 19, "completed": 19, "next_episode": null}"#).unwrap();
    assert!(up_next_item(&w, done.next_episode.as_ref(), 5, &open).is_none());

    let l: Vec<Listed> = serde_json::from_str(r#"[{"rank": 1, "listed_at": "2026-10-21T10:00:00.000Z", "type": "movie", "movie": {"title": "Metropolis", "year": 1927, "ids": {"trakt": 3}}},
            {"rank": 2, "listed_at": "2026-01-01T10:00:00.000Z", "type": "show", "show": {"title": "Patience", "year": 2024, "ids": {"trakt": 4}}}]"#).unwrap();
    let now = parse_iso8601("2026-10-22T00:00:00Z").unwrap();
    let a = watchlist_item(&l[0], now, 2, &open).unwrap();
    assert_eq!(a.id, "list:movie:3");
    assert!(a.is_new);
    assert_eq!(a.row.as_deref(), Some("watchlist"));
    let b = watchlist_item(&l[1], now, 1, &open).unwrap();
    assert_eq!(b.id, "list:show:4");
    assert!(!b.is_new);
    assert_eq!(sdk::url_encode("The Bear & co"), "The%20Bear%20%26%20co");
}

#[test]
fn the_sign_in_instruction_names_the_code() {
    let d = Device { device_code: "x".into(), user_code: "5055CC52".into(), verification_url: "https://auth.trakt.tv/activate".into(), expires_ms: 0, interval_ms: 0, asked_ms: 0, client_id: String::new(), refused: None };
    assert_eq!(instruction(&d), "Sign in: on your phone open auth.trakt.tv/activate and enter 5055CC52, then press Refresh now here.");
    // Off the TV no setting is filled in, so the first one asked for is named.
    assert_eq!(Client::connect(0).err().as_deref(), Some("Add the client ID in the plugin's settings."));
}

#[test]
fn an_app_trakt_turns_away_is_told_to_check_its_id_and_its_github_link() {
    let said = "Trakt refused this Client ID. Check it against your app at developer.trakt.tv/apps, and link your GitHub account there: Trakt refuses an app without one.";
    // A new sign-in is refused before any code is given.
    let tv = sdk::testing::Host::of::<Trakt>();
    tv.set("client_id", "id").at(1_000).answer_with("POST", &format!("{AUTH}/oauth/device/code"), answer(403, ""));
    assert_eq!(<Trakt as sdk::Plugin>::refresh(&tv.context()).unwrap_err(), said);
    drop(tv);
    // An app that loses its approval is refused with the sign-in it has, which is kept.
    let tv = signed_in();
    tv.answer_with("GET", &format!("{API}/sync/playback?extended=full,images&limit=50"), answer(403, ""));
    assert_eq!(<Trakt as sdk::Plugin>::refresh(&tv.context()).unwrap_err(), said);
    assert!(tv.kept(TOKEN_KEY).is_some());
    assert!(<Trakt as sdk::Plugin>::manifest().settings[0].help.as_deref().unwrap().starts_with("At developer.trakt.tv/apps link your GitHub account, create an app"));
}

#[test]
fn what_is_up_next_comes_in_one_request_and_show_by_show_where_trakt_will_not_list_it() {
    let listed = format!("{API}/sync/progress/up_next?extended=images&page=1&limit=36&sort_by=activity&sort_how=desc");
    let playback = format!("{API}/sync/playback?extended=full,images&limit=50");
    let serve = |tv: &sdk::testing::Host| {
        tv.set("watchlist", "false").set("recommendations", "false").set("personal_lists", "false");
        // The second episode of show 8 is paused part-way, so it is among the things to continue.
        tv.answer(&playback, r#"[{"id":1,"progress":40.0,"paused_at":"2026-10-19T09:00:00.000Z","type":"episode","episode":{"season":1,"number":2,"title":"Paused","ids":{"trakt":82}},"show":{"title":"Half","ids":{"trakt":8}}}]"#);
    };
    let show = |id: u32, title: &str, at: &str| format!(r#"{{"title":"{title}","year":2022,"ids":{{"trakt":{id}}}}}, "last_watched_at":"{at}""#);
    let next_of = |items: &[Item]| -> Vec<(String, String)> { items.iter().filter(|it| it.row.as_deref() == Some("upnext")).map(|it| (it.id.clone(), it.subtitle.clone().unwrap_or_default())).collect() };
    let wanted = [("next:7".to_string(), "Who Is Alive?".to_string()), ("next:9".to_string(), "Later".to_string())];

    let tv = signed_in();
    serve(&tv);
    tv.answer(
        &listed,
        r#"[{"show":{"title":"Older","year":2020,"ids":{"trakt":9}},"progress":{"aired":8,"completed":2,"last_watched_at":"2026-10-01T09:00:00.000Z","next_episode":{"season":1,"number":3,"title":"Later","ids":{"trakt":93}}}},
            {"show":{"title":"Severance","year":2022,"ids":{"trakt":7}},"progress":{"aired":19,"completed":12,"last_watched_at":"2026-10-19T09:00:00.000Z","next_episode":{"season":2,"number":3,"title":"Who Is Alive?","ids":{"trakt":73}}}},
            {"show":{"title":"Done","ids":{"trakt":6}},"progress":{"aired":8,"completed":8,"last_watched_at":"2026-10-20T09:00:00.000Z","next_episode":null}},
            {"show":{"title":"Half","ids":{"trakt":8}},"progress":{"aired":8,"completed":1,"last_watched_at":"2026-10-21T09:00:00.000Z","next_episode":{"season":1,"number":2,"title":"Paused","ids":{"trakt":82}}}}]"#,
    );
    // The show watched last comes first, one that is finished has nothing next, and a paused episode is not shown twice.
    assert_eq!(next_of(&<Trakt as sdk::Plugin>::refresh(&tv.context()).unwrap()), wanted);
    assert_eq!(tv.requests().iter().map(|r| r.url.as_str()).collect::<Vec<_>>(), [playback.as_str(), listed.as_str()]);
    drop(tv);

    // Where Trakt refuses the list, the sign-in is kept and each show is asked about.
    // So are they where it does not come in time, or is a list of something else.
    for refusal in [Ok(answer(404, "")), Ok(answer(401, "")), Ok(answer(403, "")), Ok(answer(200, r#"{"not":"a list"}"#)), Ok(answer(200, r#"[{"movie":{"title":"Charade"}}]"#)), Ok(answer(200, r#"[{"show":{"title":"Severance","ids":{"trakt":7}},"progress":{"aired":19,"completed":12}},{"show":{"title":"Older","ids":{"trakt":9}}}]"#)), Err("The server at https://api.trakt.tv/sync/progress/up_next?… took too long to answer.")] {
        let tv = signed_in();
        serve(&tv);
        match refusal {
            Ok(refusal) => tv.answer_with("GET", &listed, refusal),
            Err(failure) => tv.fail("GET", &listed, failure),
        };
        tv.answer(&format!("{API}/sync/watched/shows?extended=noseasons,images"), &format!(r#"[{{"show":{}}},{{"show":{}}},{{"show":{}}}]"#, show(9, "Older", "2026-10-01T09:00:00.000Z"), show(7, "Severance", "2026-10-19T09:00:00.000Z"), show(6, "Done", "2026-10-20T09:00:00.000Z")));
        let progress = |id: u32| format!("{API}/shows/{id}/progress/watched?hidden=false&specials=false&count_specials=false");
        tv.answer(&progress(6), r#"{"next_episode":null}"#).answer(&progress(7), r#"{"next_episode":{"season":2,"number":3,"title":"Who Is Alive?","ids":{"trakt":73}}}"#).answer(&progress(9), r#"{"next_episode":{"season":1,"number":3,"title":"Later","ids":{"trakt":93}}}"#);
        assert_eq!(next_of(&<Trakt as sdk::Plugin>::refresh(&tv.context()).unwrap()), wanted);
        assert_eq!(tv.requests().len(), 6);
        assert!(tv.logs().iter().any(|line| line.ends_with("asking show by show")), "{:?}", tv.logs());
        assert!(tv.kept(TOKEN_KEY).is_some_and(|token| String::from_utf8(token).unwrap().contains("9000000000000")));
    }

    // A list with nothing in it is taken at its word.
    let tv = signed_in();
    serve(&tv);
    tv.answer(&listed, "[]");
    assert!(next_of(&<Trakt as sdk::Plugin>::refresh(&tv.context()).unwrap()).is_empty());
    assert_eq!(tv.requests().len(), 2);
    drop(tv);

    // A pause asked for at the list ends the refresh, as it does anywhere.
    let tv = signed_in();
    serve(&tv);
    tv.answer_with("GET", &listed, answer(429, ""));
    assert_eq!(<Trakt as sdk::Plugin>::refresh(&tv.context()).unwrap_err(), PAUSE);
}

/// A TV signed in to Trakt, with the settings filled in.
fn signed_in() -> sdk::testing::Host {
    let tv = sdk::testing::Host::of::<Trakt>();
    tv.set("client_id", "id").set("client_secret", "secret").at(1_000);
    tv.keep(TOKEN_KEY, r#"{"access":"tok","refresh":"r","expires_ms":9000000000000,"lifetime_ms":7776000000}"#);
    tv
}

fn answer(status: u16, body: &str) -> sdk::HttpResponse {
    sdk::HttpResponse { status, body: body.into(), ..Default::default() }
}

fn word(what: Deed, item: &str) -> Told {
    Told { what, item: item.into() }
}

#[test]
fn a_mark_is_added_to_the_history_and_its_pause_cleared_at_the_next_refresh() {
    let tv = signed_in();
    tv.set("upnext", "false").set("watchlist", "false").set("recommendations", "false").set("personal_lists", "false");
    tv.answer(&format!("{API}/sync/playback?extended=full,images&limit=50"), PLAYBACK);
    let shown = Trakt::refresh(&RefreshContext { now_ms: 1_000, ..Default::default() }).unwrap();
    assert_eq!(shown.iter().map(|item| item.id.as_str()).collect::<Vec<_>>(), ["resume:movie:100", "resume:episode:555"]);
    // A show's year is what tells it from another of the same name.
    assert_eq!(shown.iter().map(|item| item.year).collect::<Vec<_>>(), [Some(1963), Some(2022)]);

    // The mark on the episode goes to the history in one request that carries the sign-in.
    // A hide, and a mark on something that is not a pause, ask nothing of Trakt.
    tv.answer_with("POST", &format!("{API}/sync/history"), answer(201, r#"{"added":{"movies":0,"episodes":1},"not_found":{"movies":[],"episodes":[]}}"#));
    Trakt::told(&[word(Deed::Hidden, "resume:movie:100"), word(Deed::Watched, "resume:episode:555"), word(Deed::Watched, "next:1390"), word(Deed::Shown, "list:movie:3")]).unwrap();
    let sent = tv.requests().into_iter().filter(|r| r.method == "POST").collect::<Vec<_>>();
    assert_eq!(sent.len(), 1);
    assert_eq!(sent[0].url, format!("{API}/sync/history"));
    assert_eq!(sent[0].headers.get("Authorization").map(String::as_str), Some("Bearer tok"));
    assert_eq!(serde_json::from_str::<serde_json::Value>(sent[0].body.as_deref().unwrap()).unwrap(), serde_json::json!({ "movies": [], "episodes": [{ "ids": { "trakt": 555 } }] }));
    assert!(tv.logs().iter().any(|line| line == "info: added 1 of 1 to the history at Trakt"), "{:?}", tv.logs());

    // The next refresh clears that pause at Trakt and no longer shows it. The film's stays.
    tv.answer_with("DELETE", &format!("{API}/sync/playback/14"), answer(204, ""));
    let shown = Trakt::refresh(&RefreshContext { now_ms: 2_000, ..Default::default() }).unwrap();
    assert_eq!(shown.iter().map(|item| item.id.as_str()).collect::<Vec<_>>(), ["resume:movie:100"]);
    let cleared: Vec<String> = tv.requests().into_iter().filter(|r| r.method == "DELETE").map(|r| r.url).collect();
    assert_eq!(cleared, [format!("{API}/sync/playback/14")]);
}

#[test]
fn only_the_newest_of_the_watchlist_is_asked_for() {
    let tv = signed_in();
    tv.set("upnext", "false").set("recommendations", "false").set("personal_lists", "false");
    tv.answer(&format!("{API}/sync/playback?extended=full,images&limit=50"), "[]");
    tv.answer(
        &format!("{API}/sync/watchlist/movies/added/desc?extended=images&page=1&limit=24"),
        r#"[{"listed_at": "2026-10-21T10:00:00.000Z", "type": "movie", "movie": {"title": "Metropolis", "year": 1927, "ids": {"trakt": 3}}}]"#,
    );
    tv.answer(
        &format!("{API}/sync/watchlist/shows/added/desc?extended=images&page=1&limit=24"),
        r#"[{"listed_at": "2026-10-22T10:00:00.000Z", "type": "show", "show": {"title": "Patience", "year": 2024, "ids": {"trakt": 4}}}]"#,
    );
    let shown = Trakt::refresh(&RefreshContext { now_ms: 1_000, ..Default::default() }).unwrap();
    assert_eq!(shown.iter().map(|item| item.id.as_str()).collect::<Vec<_>>(), ["list:show:4", "list:movie:3"]);
    assert_eq!(tv.requests().len(), 3);
}

#[test]
fn a_mark_that_cannot_be_passed_on_says_why_and_leaves_the_sign_in_alone() {
    // With nothing told that Trakt keeps, nothing is asked and no sign-in is needed.
    let tv = sdk::testing::Host::of::<Trakt>();
    assert_eq!(Trakt::told(&[word(Deed::Hidden, "resume:episode:555"), word(Deed::Watched, "list:show:4")]), Ok(()));
    assert!(tv.requests().is_empty());
    // With no sign-in in use the mark is not sent, and none is started from here.
    tv.set("client_id", "id").set("client_secret", "secret").at(1_000);
    assert!(Trakt::told(&[word(Deed::Watched, "resume:movie:100")]).unwrap_err().contains("no sign-in in use"));
    tv.keep(TOKEN_KEY, r#"{"access":"tok","refresh":"r","expires_ms":500,"lifetime_ms":100}"#);
    assert!(Trakt::told(&[word(Deed::Watched, "resume:movie:100")]).unwrap_err().contains("no sign-in in use"));
    assert!(tv.requests().is_empty());
    drop(tv);

    // A refusal is an error for the log, and the kept sign-in is as it was for the refresh.
    let tv = signed_in();
    let before = tv.kept(TOKEN_KEY);
    tv.answer_with("POST", &format!("{API}/sync/history"), answer(401, ""));
    assert_eq!(Trakt::told(&[word(Deed::Watched, "resume:movie:100")]).unwrap_err(), "Trakt answered HTTP 401 when asked to add 1 to the history");
    assert_eq!(tv.kept(TOKEN_KEY), before);
    assert_eq!(tv.kept(CLEARED_KEY), None);
}

#[test]
fn only_so_many_cleared_pauses_are_remembered_and_a_new_pause_of_the_same_thing_is_kept() {
    let tv = signed_in();
    tv.set("upnext", "false").set("watchlist", "false").set("recommendations", "false").set("personal_lists", "false");
    let earlier: Vec<u64> = (101..=100 + CLEARED_KEPT as u64).collect();
    tv.keep(CLEARED_KEY, serde_json::to_string(&earlier).unwrap());
    // Pauses as the version before kept them, one number for each item.
    tv.keep(PAUSES_KEY, r#"{"resume:episode:555":14}"#);
    tv.answer_with("POST", &format!("{API}/sync/history"), answer(201, r#"{"added":{"movies":0,"episodes":1}}"#));
    Trakt::told(&[word(Deed::Watched, "resume:episode:555")]).unwrap();
    let kept: Vec<u64> = serde_json::from_slice(&tv.kept(CLEARED_KEY).unwrap()).unwrap();
    assert_eq!((kept.len(), kept[0], *kept.last().unwrap()), (CLEARED_KEPT, 102, 14));

    // The same episode paused again is another pause to Trakt, and is shown.
    let again = PLAYBACK.replace(r#""id": 14"#, r#""id": 15"#);
    tv.answer(&format!("{API}/sync/playback?extended=full,images&limit=50"), &again);
    let shown = Trakt::refresh(&RefreshContext { now_ms: 2_000, ..Default::default() }).unwrap();
    assert!(shown.iter().any(|item| item.id == "resume:episode:555"));
    assert!(tv.requests().iter().all(|r| r.method != "DELETE"));
    // A pause that could not be cleared is left out all the same, and tried again.
    tv.keep(CLEARED_KEY, "[15]");
    tv.answer_with("DELETE", &format!("{API}/sync/playback/15"), answer(429, ""));
    let shown = Trakt::refresh(&RefreshContext { now_ms: 3_000, ..Default::default() }).unwrap();
    assert!(shown.iter().all(|item| item.id != "resume:episode:555"));
    assert!(tv.logs().iter().any(|line| line.contains("HTTP 429 when clearing a pause")), "{:?}", tv.logs());
}

#[test]
fn cleared_pauses_take_turns_so_one_that_keeps_failing_holds_up_none() {
    let tv = signed_in();
    tv.set("upnext", "false").set("watchlist", "false").set("recommendations", "false").set("personal_lists", "false");
    tv.answer(&format!("{API}/sync/playback?extended=full,images&limit=50"), PLAYBACK);
    tv.keep(CLEARED_KEY, "[13,14]");
    tv.answer_with("DELETE", &format!("{API}/sync/playback/13"), answer(500, ""));
    tv.answer_with("DELETE", &format!("{API}/sync/playback/14"), answer(500, ""));
    let deleted = || tv.requests().into_iter().filter(|r| r.method == "DELETE").map(|r| r.url.rsplit('/').next().unwrap().to_string()).collect::<Vec<_>>();
    for now_ms in [2_000, 3_000, 4_000] {
        let shown = Trakt::refresh(&RefreshContext { now_ms, ..Default::default() }).unwrap();
        assert!(shown.is_empty());
    }
    assert_eq!(deleted(), ["13", "14", "13"]);
}

#[test]
fn a_mark_clears_every_pause_of_the_thing() {
    let tv = signed_in();
    tv.set("upnext", "false").set("watchlist", "false").set("recommendations", "false").set("personal_lists", "false");
    // Trakt lists two pauses of the same episode.
    let twice = PLAYBACK.replacen(r#"{"progress": 10, "type": "podcast"}"#, r#"{"progress": 30, "paused_at": "2026-10-19T20:00:00.000Z", "id": 16, "type": "episode", "episode": {"season": 2, "number": 4, "ids": {"trakt": 555}}, "show": {"title": "The Bear", "year": 2022, "ids": {"trakt": 1390}}}"#, 1);
    tv.answer(&format!("{API}/sync/playback?extended=full,images&limit=50"), &twice);
    let shown = Trakt::refresh(&RefreshContext { now_ms: 1_000, ..Default::default() }).unwrap();
    assert_eq!(shown.iter().map(|item| item.id.as_str()).collect::<Vec<_>>(), ["resume:movie:100", "resume:episode:555"]);

    tv.answer_with("POST", &format!("{API}/sync/history"), answer(201, r#"{"added":{"movies":0,"episodes":1}}"#));
    Trakt::told(&[word(Deed::Watched, "resume:episode:555")]).unwrap();
    assert_eq!(serde_json::from_slice::<Vec<u64>>(&tv.kept(CLEARED_KEY).unwrap()).unwrap(), [14, 16]);

    // Neither pause comes back under the tile, and each is cleared at a refresh of its own.
    tv.answer_with("DELETE", &format!("{API}/sync/playback/14"), answer(204, ""));
    tv.answer_with("DELETE", &format!("{API}/sync/playback/16"), answer(204, ""));
    for now_ms in [2_000, 3_000] {
        let shown = Trakt::refresh(&RefreshContext { now_ms, ..Default::default() }).unwrap();
        assert_eq!(shown.iter().map(|item| item.id.as_str()).collect::<Vec<_>>(), ["resume:movie:100"]);
    }
    let deleted: Vec<String> = tv.requests().into_iter().filter(|r| r.method == "DELETE").map(|r| r.url).collect();
    assert_eq!(deleted, [format!("{API}/sync/playback/14"), format!("{API}/sync/playback/16")]);
}

#[test]
fn a_mark_before_any_refresh_has_listed_the_pauses_says_its_pause_stays() {
    let tv = signed_in();
    tv.answer_with("POST", &format!("{API}/sync/history"), answer(201, r#"{"added":{"movies":1,"episodes":0}}"#));
    Trakt::told(&[word(Deed::Watched, "resume:movie:100")]).unwrap();
    assert!(tv.requests().iter().any(|r| r.url == format!("{API}/sync/history")));
    assert!(tv.logs().iter().any(|line| line.starts_with("info: no pause of resume:movie:100 is known, so it stays paused at Trakt")), "{:?}", tv.logs());
    assert_eq!(serde_json::from_slice::<Vec<u64>>(&tv.kept(CLEARED_KEY).unwrap()).unwrap(), Vec::<u64>::new());
}

#[test]
fn a_sign_in_code_outlives_a_bad_answer_from_trakt() {
    let tv = sdk::testing::Host::of::<Trakt>();
    tv.set("client_id", "id").set("client_secret", "secret").at(1_000);
    tv.keep(DEVICE_KEY, r#"{"device_code":"dev","user_code":"5055CC52","verification_url":"https://auth.trakt.tv/activate","expires_ms":600000}"#);
    // A fault at Trakt while the code is being typed in leaves the same code on the page.
    tv.answer_with("POST", &format!("{AUTH}/oauth/device/token"), answer(502, ""));
    let said = Trakt::refresh(&RefreshContext { now_ms: 1_000, ..Default::default() }).unwrap_err();
    assert!(said.contains("5055CC52"), "{said}");
    assert!(tv.kept(DEVICE_KEY).is_some());
    assert_eq!(tv.requests().len(), 1);
    drop(tv);

    // A code that has run out at Trakt is let go, and a new one asked for.
    let tv = sdk::testing::Host::of::<Trakt>();
    tv.set("client_id", "id").set("client_secret", "secret").at(1_000);
    tv.keep(DEVICE_KEY, r#"{"device_code":"dev","user_code":"5055CC52","verification_url":"https://auth.trakt.tv/activate","expires_ms":600000}"#);
    tv.answer_with("POST", &format!("{AUTH}/oauth/device/token"), answer(410, ""));
    tv.answer_with("POST", &format!("{AUTH}/oauth/device/code"), answer(200, r#"{"device_code":"new","user_code":"A1B2C3D4","verification_url":"https://auth.trakt.tv/activate","expires_in":600,"interval":5}"#));
    let said = Trakt::refresh(&RefreshContext { now_ms: 1_000, ..Default::default() }).unwrap_err();
    assert!(said.contains("A1B2C3D4") && !said.contains("5055CC52"), "{said}");
}

#[test]
fn a_client_secret_trakt_refuses_is_said_and_the_code_still_works_once_it_is_right() {
    const CODE: &str = r#"{"device_code":"dev","user_code":"5055CC52","verification_url":"https://auth.trakt.tv/activate","expires_ms":600000,"interval_ms":6000,"client_id":"id"}"#;
    const REFUSED: &str = r#"{"error":"invalid_client","error_description":"client not found"}"#;
    let poll = format!("{AUTH}/oauth/device/token");
    let tv = sdk::testing::Host::of::<Trakt>();
    tv.set("client_id", "id").set("client_secret", "wrong").set("upnext", "false").set("watchlist", "false").set("recommendations", "false").set("personal_lists", "false").at(10_000);
    tv.keep(DEVICE_KEY, CODE);
    let refresh = |now_ms: i64| Trakt::refresh(&RefreshContext { now_ms, ..Default::default() });
    tv.answer_with("POST", &poll, answer(401, REFUSED));
    tv.answer_with("POST", &poll, answer(200, SIGNED_IN));
    let said = refresh(10_000).unwrap_err();
    assert!(said.contains("refused the client secret") && !said.contains("5055CC52"), "{said}");
    // A refresh too soon for another poll says the same, and asks Trakt nothing.
    assert_eq!(refresh(12_000).unwrap_err(), said);
    assert_eq!(tv.requests().len(), 1);

    // A secret put right has not been refused, so the code shows until it can be tried.
    tv.set("client_secret", "right");
    assert!(refresh(13_000).unwrap_err().contains("5055CC52"));
    assert_eq!(tv.requests().len(), 1);
    // Then the code the person has already entered signs the TV in.
    tv.answer(&format!("{API}/sync/playback?extended=full,images&limit=50"), "[]");
    assert_eq!(refresh(17_000).map(|items| items.len()), Ok(0));
    assert_eq!(sent_to(&tv, "/oauth/device/token")["code"], "dev");
    assert!(tv.requests().iter().all(|r| !r.url.ends_with("/oauth/device/code")));
    drop(tv);

    // An app with no secret typed is told that it may have one.
    let tv = sdk::testing::Host::of::<Trakt>();
    tv.set("client_id", "id").at(10_000);
    tv.keep(DEVICE_KEY, CODE);
    tv.answer_with("POST", &poll, answer(403, REFUSED));
    tv.answer_with("POST", &poll, answer(400, ""));
    assert!(refresh(10_000).unwrap_err().contains("has a client secret"));
    // Once Trakt takes the poll again the code is back on the page, and stays there.
    assert!(refresh(17_000).unwrap_err().contains("5055CC52"));
    assert!(refresh(19_000).unwrap_err().contains("5055CC52"));
    drop(tv);

    // A 403 that is not Trakt's own, as from a firewall in front of it, leaves the code on the page.
    let tv = sdk::testing::Host::of::<Trakt>();
    tv.set("client_id", "id").set("client_secret", "right").at(10_000);
    tv.keep(DEVICE_KEY, CODE);
    tv.answer_with("POST", &poll, answer(403, "<html>Access denied</html>"));
    assert!(refresh(10_000).unwrap_err().contains("5055CC52"));
    assert!(refresh(12_000).unwrap_err().contains("5055CC52"));
    drop(tv);

    // A code asked for with another Client ID is let go, and a new one asked for.
    let tv = sdk::testing::Host::of::<Trakt>();
    tv.set("client_id", "other").at(10_000);
    tv.keep(DEVICE_KEY, CODE);
    tv.answer_with("POST", &format!("{AUTH}/oauth/device/code"), answer(200, r#"{"device_code":"new","user_code":"A1B2C3D4","verification_url":"https://auth.trakt.tv/activate","expires_in":600,"interval":5}"#));
    assert!(refresh(10_000).unwrap_err().contains("A1B2C3D4"));
    assert!(tv.requests().iter().all(|r| !r.url.ends_with("/oauth/device/token")));
}

/// The body of the last request to the sign-in endpoint at `path`.
fn sent_to(tv: &sdk::testing::Host, path: &str) -> serde_json::Value {
    let request = tv.requests().into_iter().rfind(|r| r.url == format!("{AUTH}{path}")).unwrap();
    serde_json::from_str(request.body.as_deref().unwrap()).unwrap()
}

const SIGNED_IN: &str = r#"{"access_token":"new","token_type":"bearer","expires_in":604800,"refresh_token":"r2","scope":"public","created_at":1}"#;

#[test]
fn an_app_without_a_client_secret_signs_in_and_renews() {
    let tv = sdk::testing::Host::of::<Trakt>();
    tv.set("client_id", "id").set("upnext", "false").set("watchlist", "false").set("recommendations", "false").set("personal_lists", "false").at(1_000);
    tv.answer_with("POST", &format!("{AUTH}/oauth/device/code"), answer(200, r#"{"device_code":"dev","user_code":"A1B2C3D4","verification_url":"https://auth.trakt.tv/activate","expires_in":600,"interval":6}"#));
    let refresh = |now_ms: i64| Trakt::refresh(&RefreshContext { now_ms, ..Default::default() });
    assert!(refresh(1_000).unwrap_err().contains("A1B2C3D4"));
    assert_eq!(sent_to(&tv, "/oauth/device/code"), serde_json::json!({ "client_id": "id" }));

    // The page refreshes sooner than Trakt lets the code be polled, so that one asks nothing.
    assert!(refresh(6_000).unwrap_err().contains("A1B2C3D4"));
    assert_eq!(tv.requests().len(), 1);
    tv.answer_with("POST", &format!("{AUTH}/oauth/device/token"), answer(400, ""));
    tv.answer_with("POST", &format!("{AUTH}/oauth/device/token"), answer(200, SIGNED_IN));
    assert!(refresh(11_000).unwrap_err().contains("A1B2C3D4"));
    assert!(refresh(16_000).unwrap_err().contains("A1B2C3D4"));
    assert_eq!(tv.requests().len(), 2);

    tv.answer(&format!("{API}/sync/playback?extended=full,images&limit=50"), "[]");
    assert_eq!(refresh(21_000).map(|items| items.len()), Ok(0));
    assert_eq!(sent_to(&tv, "/oauth/device/token"), serde_json::json!({ "code": "dev", "client_id": "id" }));
    assert_eq!(tv.kept(DEVICE_KEY), None);

    // A week on the sign-in is renewed, still with no secret.
    tv.answer_with("POST", &format!("{AUTH}/oauth/token"), answer(200, SIGNED_IN));
    refresh(21_000 + WEEK_MS).unwrap();
    let sent = sent_to(&tv, "/oauth/token");
    assert_eq!((sent["refresh_token"].as_str(), sent["client_id"].as_str(), sent.get("client_secret")), (Some("r2"), Some("id"), None));
}

#[test]
fn an_older_app_still_sends_its_client_secret() {
    let tv = signed_in();
    tv.set("upnext", "false").set("watchlist", "false").set("recommendations", "false").set("personal_lists", "false");
    tv.keep(TOKEN_KEY, r#"{"access":"tok","refresh":"r","expires_ms":0,"lifetime_ms":100}"#);
    tv.answer_with("POST", &format!("{AUTH}/oauth/token"), answer(200, SIGNED_IN));
    tv.answer_with("POST", &format!("{AUTH}/oauth/token"), answer(400, r#"{"error":"invalid_grant","error_description":"session not found"}"#));
    tv.answer(&format!("{API}/sync/playback?extended=full,images&limit=50"), "[]");
    Trakt::refresh(&RefreshContext { now_ms: 1_000, ..Default::default() }).unwrap();
    assert_eq!(sent_to(&tv, "/oauth/token")["client_secret"], "secret");

    // A refused renewal goes on to a new code, and the poll for it carries the secret too.
    tv.keep(TOKEN_KEY, r#"{"access":"tok","refresh":"r","expires_ms":0,"lifetime_ms":100}"#);
    tv.keep(DEVICE_KEY, r#"{"device_code":"dev","user_code":"5055CC52","verification_url":"https://auth.trakt.tv/activate","expires_ms":600000}"#);
    tv.answer_with("POST", &format!("{AUTH}/oauth/device/token"), answer(400, ""));
    assert!(Trakt::refresh(&RefreshContext { now_ms: 1_000, ..Default::default() }).unwrap_err().contains("5055CC52"));
    assert_eq!(sent_to(&tv, "/oauth/device/token"), serde_json::json!({ "code": "dev", "client_id": "id", "client_secret": "secret" }));
}

fn token(expires_ms: i64, lifetime_ms: i64) -> Token {
    Token { access: "old".into(), refresh: "r".into(), expires_ms, lifetime_ms }
}

#[test]
fn renewal_is_due_when_a_fifth_of_the_life_is_left() {
    let day = 86_400_000;
    assert!(!token(day, day).due(0));
    assert!(!token(day, day).due(day - 5 * HOUR_MS));
    assert!(token(day, day).due(day - 4 * HOUR_MS));
    assert!(!token(90 * day, 90 * day).due(60 * day));
    assert!(token(90 * day, 90 * day).due(75 * day));
    // A token saved before its lifetime was kept renews a week ahead, as it did.
    let old: Token = serde_json::from_str(r#"{"access": "a", "refresh": "r", "expires_ms": 1000000000}"#).unwrap();
    assert!(old.due(1_000_000_000 - WEEK_MS + 1));
    assert!(!old.due(1_000_000_000 - WEEK_MS - 1));
}

#[test]
fn only_a_refused_renewal_asks_for_a_new_sign_in() {
    assert!(matches!(after_renewal(token(10, 10), Err(RenewError::Refused(401)), 0), Renewed::SignInAgain));
    assert!(matches!(after_renewal(token(10, 10), Err(RenewError::Failed("HTTP 503".into())), 0), Renewed::Use(t) if t.access == "old"));
    assert!(matches!(after_renewal(token(10, 10), Err(RenewError::Failed("timed out".into())), 20), Renewed::TryLater(e) if e == "Could not renew the Trakt sign-in. It tries again on the next refresh."));
    assert!(matches!(after_renewal(token(10, 10), Ok(token(99, 99)), 0), Renewed::Use(t) if t.expires_ms == 99));
}

#[test]
fn signed_out_it_asks_for_a_code_again_and_keeps_nothing_of_the_old_account() {
    let tv = signed_in();
    tv.keep(PAUSES_KEY, r#"{"resume:movie:100":[7]}"#).keep(CLEARED_KEY, "[7]").keep(TRIED_KEY, "7");
    assert!(tv.sign_out());
    assert_eq!((tv.kept(TOKEN_KEY), tv.kept(PAUSES_KEY), tv.kept(CLEARED_KEY), tv.kept(TRIED_KEY)), (None, None, None, None));
    // A mark finds no sign-in and asks nothing.
    assert!(Trakt::told(&[word(Deed::Watched, "resume:movie:100")]).unwrap_err().contains("no sign-in in use"));
    assert!(tv.requests().is_empty());
    // The refresh asks for a code with the app's details, which are settings and stay.
    tv.answer_with("POST", &format!("{AUTH}/oauth/device/code"), answer(200, r#"{"device_code":"new","user_code":"A1B2C3D4","verification_url":"https://auth.trakt.tv/activate","expires_in":600,"interval":5}"#));
    let said = Trakt::refresh(&tv.context()).unwrap_err();
    assert!(said.contains("A1B2C3D4"), "{said}");
    assert_eq!(tv.requests().len(), 1);
    assert!(!tv.requests()[0].headers.contains_key("Authorization"));
    assert!(tv.kept(DEVICE_KEY).is_some() && tv.kept(TOKEN_KEY).is_none());
}

#[test]
fn the_open_with_setting_lists_all_external_id_apps_and_keeps_legacy_tv_search() {
    let manifest = Trakt::manifest();
    let choice = manifest.settings.iter().find(|s| s.key == "open_with").unwrap();
    let values: Vec<&str> = choice.options.iter().map(|o| o.value.as_str()).collect();
    assert_eq!(values, ["search", "tv_search", "stremio", "nuvio", "nuvio_play"]);
    assert_eq!(choice.default.as_deref(), Some("search"));
    assert!(choice.options.iter().all(|o| o.label.chars().count() <= sdk::MAX_OPTION_CHARS));
    assert!(manifest.rows.iter().any(|r| r.id == "recommendations" && r.style == RowStyle::Poster));

    assert_eq!(OpenWith::of(None, None), OpenWith::Search);
    assert_eq!(OpenWith::of(None, Some("true")), OpenWith::TvSearch);
    assert_eq!(OpenWith::of(Some("stremio"), Some("true")), OpenWith::Stremio);
    assert_eq!(OpenWith::of(Some("nuvio"), None), OpenWith::Nuvio);
    assert_eq!(OpenWith::of(Some("nuvio_play"), None), OpenWith::NuvioPlay);
    assert_eq!(OpenWith::of(Some("search"), Some("true")), OpenWith::Search);
}

#[test]
fn external_id_actions_target_stremio_and_nuvio_and_fall_back_to_search() {
    let both = Ids { trakt: 1, slug: None, imdb: Some("tt0816692".into()), tmdb: Some(157336) };
    let tmdb_only = Ids { trakt: 2, slug: None, imdb: None, tmdb: Some(1396) };
    let none = Ids { trakt: 3, slug: None, imdb: Some(" ".into()), tmdb: Some(0) };

    let stremio_movie = open_action(OpenWith::Stremio, "movie", &both, None, "Interstellar");
    assert_eq!(stremio_movie.view.as_deref(), Some("intent:///detail/movie/tt0816692#Intent;scheme=stremio;package=com.stremio.one;end"));
    assert_eq!(stremio_movie.fallback_launch.as_deref(), Some("com.stremio.one"));

    let stremio_ep = open_action(OpenWith::Stremio, "episode", &both, Some((2, 4)), "Show");
    assert_eq!(stremio_ep.view.as_deref(), Some("intent:///detail/series/tt0816692/tt0816692%3A2%3A4#Intent;scheme=stremio;package=com.stremio.one;end"));

    let stremio_missing = open_action(OpenWith::Stremio, "show", &tmdb_only, None, "Breaking Bad");
    assert_eq!(stremio_missing.search.as_deref(), Some("Breaking Bad"));

    let nuvio_imdb = open_action(OpenWith::Nuvio, "movie", &both, None, "Interstellar");
    assert_eq!(nuvio_imdb.view.as_deref(), Some("nuvio://detail/movie/tt0816692"));
    assert_eq!(nuvio_imdb.fallback_launch.as_deref(), Some("com.nuvio.tv"));

    let nuvio_tmdb = open_action(OpenWith::NuvioPlay, "show", &tmdb_only, None, "Breaking Bad");
    assert_eq!(nuvio_tmdb.view.as_deref(), Some("nuvio://detail/series/tmdb:1396"));
    assert_eq!(nuvio_tmdb.fallback_launch.as_deref(), Some("com.nuvio.app"));

    let nuvio_missing = open_action(OpenWith::Nuvio, "movie", &none, None, "Unknown");
    assert_eq!(nuvio_missing.search.as_deref(), Some("Unknown"));
}

#[test]
fn recommendations_interleave_movies_and_shows_and_use_the_chosen_app() {
    let tv = signed_in();
    tv.set("upnext", "false").set("watchlist", "false").set("personal_lists", "false").set("open_with", "nuvio");
    tv.answer(&format!("{API}/sync/playback?extended=full,images&limit=50"), "[]");
    tv.answer(
        &format!("{API}/recommendations/movies?extended=images&limit=24"),
        r#"[
            {"title": "Interstellar", "year": 2014, "ids": {"trakt": 10, "imdb": "tt0816692", "tmdb": 157336}, "images": {"poster": ["walter.trakt.tv/m1.jpg"]}},
            {"title": "Inception", "year": 2010, "ids": {"trakt": 11, "tmdb": 27205}}
        ]"#,
    );
    tv.answer(
        &format!("{API}/recommendations/shows?extended=images&limit=24"),
        r#"[
            {"title": "Severance", "year": 2022, "ids": {"trakt": 20, "imdb": "tt11280740"}}
        ]"#,
    );
    let shown = Trakt::refresh(&RefreshContext { now_ms: 1_000, ..Default::default() }).unwrap();
    assert_eq!(shown.iter().map(|item| item.id.as_str()).collect::<Vec<_>>(), ["rec:movie:10", "rec:show:20", "rec:movie:11"]);
    assert!(shown.iter().all(|item| item.row.as_deref() == Some("recommendations")));
    assert_eq!(shown[0].poster.as_deref(), Some("https://walter.trakt.tv/m1.jpg"));
    assert_eq!(shown[0].action.view.as_deref(), Some("nuvio://detail/movie/tt0816692"));
    assert_eq!(shown[1].action.view.as_deref(), Some("nuvio://detail/series/tt11280740"));
    assert_eq!(shown[2].action.view.as_deref(), Some("nuvio://detail/movie/tmdb:27205"));
    assert!(shown[0].weight > shown[1].weight && shown[1].weight > shown[2].weight);
}

#[test]
fn personal_lists_settings_and_user_normalization() {
    let manifest = Trakt::manifest();
    let toggle = manifest.settings.iter().find(|s| s.key == "personal_lists").unwrap();
    assert_eq!(toggle.kind, SettingKind::Toggle);
    assert_eq!(toggle.default.as_deref(), Some("true"));

    let user = manifest.settings.iter().find(|s| s.key == "lists_user").unwrap();
    assert_eq!(user.kind, SettingKind::Text);
    assert!(!user.required);

    let filter = manifest.settings.iter().find(|s| s.key == "lists_filter").unwrap();
    assert_eq!(filter.kind, SettingKind::List);
    assert!(!filter.required);

    assert_eq!(lists_user(None), "me");
    assert_eq!(lists_user(Some("")), "me");
    assert_eq!(lists_user(Some("   ")), "me");
    assert_eq!(lists_user(Some("@")), "me");
    assert_eq!(lists_user(Some(" @alice ")), "alice");
    assert_eq!(lists_user(Some("alice-slug")), "alice-slug");
}

#[test]
fn personal_list_filtering_and_title_truncation() {
    let parsed = parse_lists_filter(Some(" Comfort Movies , sci-fi-queue\n42;  "));
    assert_eq!(parsed, ["Comfort Movies", "sci-fi-queue", "42"]);
    assert!(parse_lists_filter(None).is_empty());

    let lists = vec![
        PersonalList { name: "Comfort Movies".into(), item_count: Some(5), ids: Ids { trakt: 1, slug: Some("comfort-movies".into()), ..Default::default() } },
        PersonalList { name: "Empty List".into(), item_count: Some(0), ids: Ids { trakt: 2, slug: Some("empty-list".into()), ..Default::default() } },
        PersonalList { name: "Sci-Fi Queue".into(), item_count: None, ids: Ids { trakt: 3, slug: Some("sci-fi-queue".into()), ..Default::default() } },
        PersonalList { name: "No ID".into(), item_count: Some(3), ids: Ids { trakt: 0, slug: Some("no-id".into()), ..Default::default() } },
        PersonalList { name: "By ID".into(), item_count: Some(4), ids: Ids { trakt: 42, slug: Some("by-id".into()), ..Default::default() } },
        PersonalList { name: "Other".into(), item_count: Some(2), ids: Ids { trakt: 9, slug: Some("other".into()), ..Default::default() } },
    ];

    let unfiltered = filter_personal_lists(lists.clone(), &[]);
    assert_eq!(unfiltered.iter().map(|l| l.ids.trakt).collect::<Vec<_>>(), [1, 3, 42, 9]);

    let wanted = parse_lists_filter(Some("comfort movies, SCI-FI-QUEUE, 42, missing-list"));
    let filtered = filter_personal_lists(lists, &wanted);
    assert_eq!(filtered.iter().map(|l| l.ids.trakt).collect::<Vec<_>>(), [1, 3, 42]);

    assert_eq!(personal_list_title("Comfort Movies"), "Comfort Movies on Trakt");
    let very_long = "A".repeat(80);
    let heading = personal_list_title(&very_long);
    assert!(heading.ends_with(" on Trakt"), "{heading}");
    assert!(heading.contains('…'), "{heading}");
    assert!(heading.chars().count() <= MAX_ROW_TITLE_CHARS, "{heading} ({})", heading.chars().count());
}

#[test]
fn personal_lists_publish_dynamic_rows_and_do_not_collide_with_watchlist() {
    let tv = signed_in();
    tv.set("upnext", "false").set("recommendations", "false").set("open_with", "nuvio");
    tv.answer(&format!("{API}/sync/playback?extended=full,images&limit=50"), "[]");
    tv.answer(
        &format!("{API}/sync/watchlist/movies/added/desc?extended=images&page=1&limit=24"),
        r#"[{"listed_at": "2026-10-21T10:00:00.000Z", "type": "movie", "movie": {"title": "Interstellar", "year": 2014, "ids": {"trakt": 10, "imdb": "tt0816692"}}}]"#,
    );
    tv.answer(&format!("{API}/sync/watchlist/shows/added/desc?extended=images&page=1&limit=24"), "[]");
    tv.answer(
        &format!("{API}/users/me/lists?sort_how=asc"),
        r#"[
            {"name": "Favorites", "item_count": 2, "ids": {"trakt": 101, "slug": "favorites"}},
            {"name": "Empty Known", "item_count": 0, "ids": {"trakt": 102, "slug": "empty-known"}},
            {"name": "Only People", "item_count": 1, "ids": {"trakt": 103, "slug": "only-people"}}
        ]"#,
    );
    tv.answer(
        &format!("{API}/users/me/lists/101/items/movies,shows?extended=images&page=1&limit=24"),
        r#"[
            {"listed_at": "2026-10-22T10:00:00.000Z", "type": "movie", "movie": {"title": "Interstellar", "year": 2014, "ids": {"trakt": 10, "imdb": "tt0816692"}, "images": {"poster": ["walter.trakt.tv/p1.jpg"]}}},
            {"listed_at": "2026-10-20T10:00:00.000Z", "type": "show", "show": {"title": "Severance", "year": 2022, "ids": {"trakt": 20, "imdb": "tt11280740"}}}
        ]"#,
    );
    tv.answer(&format!("{API}/users/me/lists/103/items/movies,shows?extended=images&page=1&limit=24"), "[]");

    let shown = Trakt::refresh(&RefreshContext { now_ms: parse_iso8601("2026-10-23T00:00:00Z").unwrap(), ..Default::default() }).unwrap();

    // Dynamic row exists only for the non-empty list.
    let rows: Vec<&Item> = shown.iter().filter(|it| it.kind == ItemKind::Row).collect();
    assert_eq!(rows.len(), 1);
    assert_eq!(rows[0].id, "plist:101");
    assert_eq!(rows[0].title, "Favorites on Trakt");
    assert_eq!(rows[0].row_style, Some(RowStyle::Poster));

    // Interstellar stays in both the watchlist and the personal list.
    let watchlist_item = shown.iter().find(|it| it.id == "list:movie:10").unwrap();
    assert_eq!(watchlist_item.row.as_deref(), Some("watchlist"));

    let plist_items: Vec<&Item> = shown.iter().filter(|it| it.kind != ItemKind::Row && it.row.as_deref() == Some("plist:101")).collect();
    assert_eq!(plist_items.iter().map(|it| it.id.as_str()).collect::<Vec<_>>(), ["plist:101:movie:10", "plist:101:show:20"]);
    assert!(plist_items[0].weight > plist_items[1].weight);
    assert!(plist_items[0].is_new);
    assert_eq!(plist_items[0].poster.as_deref(), Some("https://walter.trakt.tv/p1.jpg"));
    assert_eq!(plist_items[0].action.view.as_deref(), Some("nuvio://detail/movie/tt0816692"));
    assert_eq!(plist_items[1].action.view.as_deref(), Some("nuvio://detail/series/tt11280740"));

    // Empty Known (item_count == 0) was never requested.
    assert!(tv.requests().iter().all(|r| !r.url.contains("/lists/102/")));
}

#[test]
fn personal_lists_use_custom_username_and_handle_single_list_failure() {
    let tv = signed_in();
    tv.set("upnext", "false").set("watchlist", "false").set("recommendations", "false").set("lists_user", "@alice smith");
    tv.answer(&format!("{API}/sync/playback?extended=full,images&limit=50"), "[]");
    tv.answer(
        &format!("{API}/users/alice%20smith/lists?sort_how=asc"),
        r#"[
            {"name": "Broken", "item_count": 1, "ids": {"trakt": 201, "slug": "broken"}},
            {"name": "Working", "item_count": 1, "ids": {"trakt": 202, "slug": "working"}}
        ]"#,
    );
    tv.answer_with("GET", &format!("{API}/users/alice%20smith/lists/201/items/movies,shows?extended=images&page=1&limit=24"), answer(500, ""));
    tv.answer(
        &format!("{API}/users/alice%20smith/lists/202/items/movies,shows?extended=images&page=1&limit=24"),
        r#"[{"type": "movie", "movie": {"title": "Arrival", "year": 2016, "ids": {"trakt": 300}}}]"#,
    );

    let shown = Trakt::refresh(&RefreshContext { now_ms: 1_000, ..Default::default() }).unwrap();
    assert_eq!(shown.iter().filter(|it| it.kind == ItemKind::Row).map(|it| it.id.as_str()).collect::<Vec<_>>(), ["plist:202"]);
    assert_eq!(shown.iter().filter(|it| it.kind != ItemKind::Row).map(|it| it.id.as_str()).collect::<Vec<_>>(), ["plist:202:movie:300"]);
    assert!(tv.logs().iter().any(|line| line.starts_with("warn: list Broken:")), "{:?}", tv.logs());
}

#[test]
fn personal_lists_cap_at_max_personal_lists() {
    let tv = signed_in();
    tv.set("upnext", "false").set("watchlist", "false").set("recommendations", "false");
    tv.answer(&format!("{API}/sync/playback?extended=full,images&limit=50"), "[]");
    let many: Vec<serde_json::Value> = (1..=20)
        .map(|n| serde_json::json!({ "name": format!("List {n}"), "item_count": 1, "ids": { "trakt": n, "slug": format!("list-{n}") } }))
        .collect();
    tv.answer(&format!("{API}/users/me/lists?sort_how=asc"), &serde_json::to_string(&many).unwrap());
    for n in 1..=20 {
        tv.answer(
            &format!("{API}/users/me/lists/{n}/items/movies,shows?extended=images&page=1&limit=24"),
            &format!(r#"[{{"type": "movie", "movie": {{"title": "Movie {n}", "year": 2020, "ids": {{"trakt": {}}}}}}}]"#, 1000 + n),
        );
    }

    let shown = Trakt::refresh(&RefreshContext { now_ms: 1_000, ..Default::default() }).unwrap();
    let row_count = shown.iter().filter(|it| it.kind == ItemKind::Row).count();
    assert_eq!(row_count, MAX_PERSONAL_LISTS);
    let item_fetches = tv.requests().into_iter().filter(|r| r.url.contains("/items/movies,shows")).count();
    assert_eq!(item_fetches, MAX_PERSONAL_LISTS);
}

#[test]
fn resolve_adds_movies_and_shows_to_trakt_watchlist() {
    let signed_in = |status: u16, body: &str| {
        let tv = sdk::testing::Host::of::<Trakt>();
        tv.at(1_000)
            .set("client_id", "cid-1")
            .keep(TOKEN_KEY, &serde_json::to_string(&Token { access: "tok-1".into(), refresh: "ref-1".into(), expires_ms: 60_000, lifetime_ms: 60_000 }).unwrap())
            .answer_with("POST", "https://api.trakt.tv/sync/watchlist", answer(status, body));
        tv
    };

    {
        let tv = signed_in(200, r#"{"added":{"movies":1,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}"#);
        let act = <Trakt as sdk::Plugin>::resolve("watchlist:add:movie:tmdb:693134").unwrap();
        assert_eq!(act.say.as_deref(), Some("Added to Trakt watchlist"));

        let req = tv.requests().last().cloned().unwrap();
        assert_eq!(req.method, "POST");
        assert_eq!(req.url, "https://api.trakt.tv/sync/watchlist");
        assert_eq!(req.headers.get("Accept").map(String::as_str), Some("application/json"));
        assert_eq!(req.headers.get("Content-Type").map(String::as_str), Some("application/json"));
        assert_eq!(req.headers.get("trakt-api-version").map(String::as_str), Some("2"));
        assert_eq!(req.headers.get("trakt-api-key").map(String::as_str), Some("cid-1"));
        assert_eq!(req.headers.get("Authorization").map(String::as_str), Some("Bearer tok-1"));
        assert_eq!(serde_json::from_str::<serde_json::Value>(req.body.as_deref().unwrap()).unwrap(), serde_json::json!({ "movies": [{ "ids": { "tmdb": 693134 } }] }));
    }

    // Show via IMDb ID
    {
        let tv = signed_in(200, r#"{"added":{"movies":0,"shows":1},"existing":{"movies":0,"shows":0},"not_found":{"movies":[],"shows":[]}}"#);
        let show_act = <Trakt as sdk::Plugin>::resolve("watchlist:add:show:imdb:tt0903747").unwrap();
        assert_eq!(show_act.say.as_deref(), Some("Added to Trakt watchlist"));
        let show_req = tv.requests().last().cloned().unwrap();
        assert_eq!(serde_json::from_str::<serde_json::Value>(show_req.body.as_deref().unwrap()).unwrap(), serde_json::json!({ "shows": [{ "ids": { "imdb": "tt0903747" } }] }));
    }

    // Existing item
    {
        let _tv = signed_in(200, r#"{"added":{"movies":0,"shows":0},"existing":{"movies":0,"shows":1},"not_found":{"movies":[],"shows":[]}}"#);
        let existing_act = <Trakt as sdk::Plugin>::resolve("watchlist:add:show:tmdb:1396").unwrap();
        assert_eq!(existing_act.say.as_deref(), Some("Already on Trakt watchlist"));
    }

    // Not found
    {
        let _tv = signed_in(200, r#"{"added":{"movies":0,"shows":0},"existing":{"movies":0,"shows":0},"not_found":{"movies":[{"ids":{"tmdb":999}}],"shows":[]}}"#);
        assert!(<Trakt as sdk::Plugin>::resolve("watchlist:add:movie:tmdb:999").is_err());
    }

    // Malformed action
    assert!(<Trakt as sdk::Plugin>::resolve("watchlist:add:movie:tmdb:0").is_err());
    assert!(<Trakt as sdk::Plugin>::resolve("unknown:action").is_err());

    // HTTP 420 / 429 / 401
    {
        let _tv = signed_in(420, "{}");
        assert_eq!(<Trakt as sdk::Plugin>::resolve("watchlist:add:movie:tmdb:693134").unwrap_err(), "Your Trakt watchlist is full.");
    }

    {
        let _tv = signed_in(429, "{}");
        assert!(<Trakt as sdk::Plugin>::resolve("watchlist:add:movie:tmdb:693134").is_err());
    }

    {
        let tv = signed_in(401, "{}");
        assert!(<Trakt as sdk::Plugin>::resolve("watchlist:add:movie:tmdb:693134").is_err());
        assert!(tv.kept(TOKEN_KEY).is_some());
    }
}

#[test]
fn resolve_requires_trakt_sign_in() {
    let tv = sdk::testing::Host::of::<Trakt>();
    tv.at(1_000).set("client_id", "cid-1");
    assert_eq!(<Trakt as sdk::Plugin>::resolve("watchlist:add:movie:tmdb:693134").unwrap_err(), "Sign in to Trakt in Settings, Plugins first.");
}
