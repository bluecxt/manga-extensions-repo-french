# Guide de Gestion du Repo (Fork bluecxt)

Ce fichier définit les règles et la structure spécifique de ce dépôt pour aider Gemini à assister l'utilisateur efficacement.

## Structure du Dépôt

- **`src/fr/`** : Extensions uniquement en français (liste triée par l'utilisateur).
- **`src/en/`** : Sélection de 4 sites anglais (`mangago`, `mangakakalot`, `manganelo`, `readcomicsonline`). `mangapark` n'est pas présent dans l'upstream actuel.
- **`src/all/`** : Extensions multilingues sélectionnées (incluant MangaDex, Hitomi, nHentai, E-Hentai, etc.).
- **`exclude_build.json`** : Fichier JSON à la racine permettant d'exclure temporairement des extensions du build GitHub Actions.
- **`keystore/`** : (Ignoré par Git) Contient la clé de signature Android `signingkey.jks`.

## GitHub Actions & CI/CD

- **Workflow :** `.github/workflows/build_push.yml`.
- **Fonctionnement :**
  1. Compile les extensions en APK.
  2. Signe les APK avec les secrets `SIGNING_KEY`, `ALIAS`, `KEY_STORE_PASSWORD`, `KEY_PASSWORD`.
  3. Génère `repo.json` (indispensable pour Komikku) avec l'empreinte SHA256 de la clé et l'icône du dépôt.
  4. Déploie tout sur la branche **`repo`**.
- **Triggers :** Se lance à chaque push sur `main` qui modifie le code source ou les scripts dans `.github/`.

## Maintenance & Évolutions

### Ajouter une extension
1. Placer le dossier dans `src/<lang>/`.
2. S'assurer qu'elle n'est pas listée dans `exclude_build.json`.
3. Pousser sur `main` pour déclencher le build.

### Exclure une extension du build
Ajouter son identifiant au format `lang.nom` (ex: `fr.mangakawaii`) ou un pattern (ex: `en.*`) dans le fichier `exclude_build.json`.

### Gestion du Catalogue
L'URL du catalogue pour Mihon/Tachiyomi/Komikku est :
`https://raw.githubusercontent.com/bluecxt/manga-extensions-repo-french/repo/index.min.json`

### Synchronisation depuis les Remotes Upstream

Les dépôts parents configurés :
- **yuzono** : `https://github.com/yuzono/tachiyomi-extensions.git` (Branche par défaut : `main` ou `keiyoushi`)
- **cursed** : `https://github.com/yuzono/cursed-manga-extensions.git` (Branche : `main` — l'ancienne branche `master` a été supprimée upstream et fusionnée dans `main`)

#### Dernière Maintenance (28 Décembre 2026)
- **État :**
  - Remotes : `yuzono/main` = `a88e23c2c3` (**113 commits** depuis `77c6655648`), `cursed/main` = `971ffe586c` (inchangé).
  - **4 thèmes `lib-multisrc/`** resynchronisés : `comiciviewer` (`#22536`), `mccms` (`#22530`), `uzaymanga` (`#22487`), `zeistmanga` (`#22496`, `ZeistMangaFilters.kt` → `Filters.kt`).
  - **Extensions suivies resynchronisées** : `src/fr/sushiscan` (`#22554`), `src/fr/nebulascans` (`#22580`), `src/fr/yureiscan` (`#22525`), `src/all/allporncomicsco` (`#22591`).
  - **`src/fr/lesporoiniens`** : migrée sur la nouvelle API (`#22572`, `versionCode = 6`). Le patch custom `IMGCHEST_DELETED_MESSAGE` n'est plus nécessaire (plus aucune référence à ImgChest).
  - **`src/all/mangadex`** : resynchronisée (`#22403`, `versionCode = 9`) avec les 4 blocs `// BLC -->` conservés (la préférence persistée `hasAvailableChapters` par langue n'existe toujours pas en amont).
  - **2 nouvelles FR importées** : `src/fr/lelscannet` (`https://lelscan.net`, SAFE), `src/fr/onvatrad` (`https://onvatrad.net`, NSFW). Le fork passe à 63 modules FR.
  - Push direct sur `main` (validation via `.github/workflows/build_push.yml`).

#### Maintenance Précédente (26 Décembre 2026)
- **État :**
  - Remotes : `yuzono/main` = `77c6655648` (**62 commits** depuis `44197b4969`), `cursed/main` = `971ffe586c` (inchangé).
  - **`core`** : lecture des IDs de trackers depuis les liens (`0c94e2c5a2`), mapping étendu types/pays → langue (`805280718d`).
  - **14 thèmes `lib-multisrc/`** resynchronisés (`fuzzydoodle`, `grouple`, `inkstory`, `libgroup`, `madara`, `mangak`, `mangataro`, `mangathemesia`, `mangaworld`, `multichan`, `natsuid`, `senkuro`, `vinetheme`, `zeistmanga`).
  - **3 extensions suivies** resynchronisées : `src/fr/astralmanga` (fix *Latest* + filtre genres, `#22457`), `src/fr/blackarmy`, `src/all/mangafire` (métadonnées 1.7 / trackers / langue d'origine).
  - **Nouvelle FR importée** : `src/fr/toonkr` (`https://toonkr.org`, `ContentWarning.NSFW`, standalone). Le fork passe à 61 modules FR.
  - **Customs & `gradle/`** : intouchés (aucune modif upstream).
  - Push direct sur `main` (validation via `.github/workflows/build_push.yml`).

#### Maintenance Précédente (25 Décembre 2026 — soir)
- **État :**
  - Remotes : `yuzono/main` = `44197b4969` (**137 commits** depuis `6a840e0b80`), `cursed/main` = `971ffe586c` (**60 commits** depuis `21c69787b5`).
  - **`core` & `lint-rules`** : synchro depuis `yuzono/main` — suppression du constructeur déprécié `SChapter(..., chapterNumber)` (`273296a728`), mapping type→langue d'origine (`2f83458d77`), `kotlin.uuid.Uuid` (`a7a3948942`).
  - **52 thèmes `lib-multisrc/`** resynchronisés depuis `yuzono/main` (métadonnées tachiyomix 1.7 : `altTitles`, `rating`, `stats`, `extraInfo`, `originalLanguage`, statuts `DROPPED`/`UPCOMING`, `volume`/`number`, chapitres verrouillés).
  - **20 extensions standards** resynchronisées depuis `yuzono/main` (`src/fr` : 14, `src/en` : 2, `src/all` : 4) + **4 extensions `cursed`** (`ehentai`, `hitomi`, `nhentai`, `pururin`, enfin migrées vers `core` + 1.7 en amont).
  - **Nouvelle FR importée** : `src/fr/mugiwaranostreaming` (`https://www.mugiwara-no-streaming.com`, `ContentWarning.MIXED`). Le fork passe à 60 modules FR.
  - **Customs préservés et adaptés** : `src/all/hentaipaw` (`chapterNumber` → `number` dans les 2 appels `SChapter(...)`), `src/fr/lesporoiniens` (métadonnées 1.7 + patch ImgChest conservé, `versionCode = 5`), `src/all/mangadex` (blocs `// BLC` + métadonnées 1.7, `versionCode = 8`), `src/all/mangaball` (blocs `// BLC` + métadonnées 1.7, `versionCode = 9`), `src/all/niadd` (tri/parsing chapitres + métadonnées 1.7, `versionCode = 9`), `src/fr/japscan` et `gradle/` intouchés.
  - Validation : via GitHub Actions PR (`.github/workflows/build_pull_request.yml`, pas de build Gradle ARM64 local).

#### Maintenance Précédente (25 Décembre 2026 — matin)
- **État :**
  - Remotes : `yuzono/main` = `6a840e0b80` (**164 commits** depuis le 15/12), `cursed/main` = `21c69787b5` (inchangé).
  - **API tachiyomix 1.7 — métadonnées riches dans `core`** (aucune casse de la 1.6, les anciens membres restent en `@Deprecated` avec conversion via `LibConversions`) :
    - `SChapter` : `volume`, `number: Double?` (`NaN` = lire le numéro dans le nom, `null` = chapitre non numéroté ; `chapterNumber: Float` conservé en déprécié), `language`, `contentAccess` (`Open`/`Unlocked`/`Locked`/`Scheduled(unlockAt)`), `note`, `stats` (vues, likes).
    - `SManga` : `rating`, `altTitles`, `stats`, `externalLinks`, `extraInfo`, `language`/`originalLanguage`, nouveaux statuts `DROPPED`/`UPCOMING`.
    - `KeiSource` : `getMangaUpdate(...).manga` n'est plus modifié pour forcer `initialized` (le paramètre porte l'info).
    - `AppSupport` détecte ces membres au runtime ; les apps qui ne les ont pas reçoivent la version 1.6.
  - **Libs & thèmes** : `lib/webviewpatch` refondu (`StripRequestedWith` → `WebViewPatchSet`, runtime `keiyoushi-runtime` v3) ; thèmes resynchronisés : `madara`, `mangataro` (grosse refonte), `mangak`, `mangacatalog`, `loneseal`, `iken`, `catharsis`, `fuzzydoodle`, `manhwaindo` (les new `blossomscans`, `qwikkomik`, `golgebahcesi` ne sont pas suivis ici).
  - **Docs** : plugin build-logic `DocsPlugin` (Dokka, `./gradlew :dokkaGenerate`, `failOnWarning = true`) + `docs/` ajouté (6 guides). Le workflow upstream `.github/workflows/docs.yml` n'est **pas** repris (il pointe sur les actions et l'URL de `keiyoushi`).
  - **Extensions** : `src/fr/scanmanga` (chargement des chapitres + téléchargement), `src/all/allporncomicsco` (passage en `/manga/` + chapitres ajax), `src/all/mangafire` (signature des requêtes avec l'heure serveur, lecture des clés, fix API). **`src/all/hennojin` supprimée** (retirée upstream).
  - **3 nouvelles FR importées depuis l'upstream** : `src/fr/blackarmy` (`https://blackarmy.fr`, MIXED), `src/fr/nebulascans` (`https://www.nebula-scans.kdns.fr`, SAFE), `src/fr/noblescans` (`https://noble-scans.com`, NSFW, thème `blossomscans`). Le thème `lib-multisrc/blossomscans` a été importé avec elles. Le fork passe à 59 modules FR.
  - Validation : `CI=true ./gradlew compileDebugKotlin` → **BUILD SUCCESSFUL** (aucune migration des customs nécessaire, la 1.7 est rétro-compatible).
  - **Attention** : `gradle/gradle-daemon-jvm.properties` et `SpotlessPlugin.kt` (RandomUAChecker + `targetExclude("**/build/**")`) sont des fichiers fork : un `git restore --source=yuzono/main -- gradle/` les écrase/supprime — les restaurer depuis `HEAD` après.

#### Maintenance Précédente (15 Décembre 2026)
- **État :**
- **État :**
  - Remotes : `yuzono/main` = `e49126a5b7` (**238 commits** depuis le 30/11), `cursed/main` = `21c69787b5` (**28 commits**).
  - **Refonte majeure des modèles de source** (upstream #21741 « use Core source models », #21746 « Vendor extensions-lib as a stub module and drop libVersion ») : les modèles vivent dans `core` (`keiyoushi.source.model.*`) et non plus dans `eu.kanade.tachiyomi.source.model.*`. Champs en camelCase (`thumbnailUrl`, `dateUpload`, `updateStrategy`, `chapterNumber`, `scanlators`, `genres`, `status = SManga.Status.*`), `SMangaUpdate.manga()` appelé, et nouvelles méthodes `KeiSource` : `getPopularMangaList`, `getLatestMangaList`, `getMangaUpdate`, `getRelatedMangaList` (les anciennes `getPopularManga`/`getLatestUpdates`/`getPageList`/`getImageUrl` deviennent `final` et délèguent via `toLib()`/`toCore()`). Un `SManga`/`SChapter` se construit toujours via `SManga.create()`/`SChapter.create()` (déprécié).
  - **Nouveaux modules racine** : `stub/` (stubs de l'app, remplace la dépendance `extensions-lib`), `lint-rules/` (règles lint `keiyoushi.lint`), `lib/webviewpatch` (de retour : `git add` depuis l'upstream, il passe par le runtime `keiyoushi-runtime`).
  - **`gradle/build-logic` resynchronisé de l'upstream** : le runtime `keiyoushiRuntime` est **réintroduit** (`Runtime.kt`, `GenerateRuntimeSourcesTask.kt`, `KeiyoushiRuntimeExtension.kt`), `libVersion` disparaît du DSL (`EXTENSION_LIB_VERSION = "1.6"` en dur), `compileOnly(project(":stub"))`, variante `:stub` pour les dépendances de projet. Les ajouts fork de `SpotlessPlugin.kt` (RandomUAChecker + `targetExclude("**/build/**")`) sont conservés.
  - **Toolchain** : `gradle/libs.versions.toml`, `gradle.properties`, `settings.gradle.kts` et wrapper repris de l'upstream — Gradle **9.9.4**, AGP 9.5.3, lint 32.5.3, `keiyoushi-runtime` v1, `:stub` et `:lint-rules` inclus, miroir Maven Central Google en CI, `org.gradle.tooling.parallel=true`. `rxjava` et `tachiyomi-lib-v14/v16` supprimés (plus utilisés).
  - **`core`, `compiler`, `lib`, `lib-multisrc`** : synchro complète (aucune divergence locale). Libs : `lib/aessiv` (nouveau crypto X25519/ChaCha20), `lib/secretstream` réduit, `clipstudioreader`, `e4p`, `publus`, `speedbinb` ; libs fork-only conservées (`randomua`, `seedrandom`, `twocaptcha`, `zipinterceptor`, `cookieinterceptor`, `cryptoaes`).
  - **71 extensions restaurées depuis `yuzono`** + **4 modules `cursed`** (`ehentai`, `hitomi`, `nhentai`, `pururin`).
  - **`libVersion` retiré** des 7 `build.gradle.kts` qui le portaient encore (`japscan`, `japscanneo`, `hentaipaw` + les 4 modules `cursed`).
  - **Customs migrés à la main vers la nouvelle API** : `src/fr/japscan`, `src/fr/japscanneo`, `src/all/hentaipaw`, `src/all/niadd`, `src/all/mangadex` (blocs BLC réappliqués sur `Filters.kt`/`MangaDex.kt` après refonte upstream du module), `src/all/mangaball`, `src/fr/lesporoiniens` (patch ImgChest conservé). `lib/randomua` migré de `eu.kanade.tachiyomi.network.GET/await` vers `keiyoushi.network.call` ; `nhentai`/`pururin` passent de `GET(...)` aux `Request.Builder`.
  - **Les 4 modules `cursed` ne sont pas migrés en amont** (`cursed/main` n'a pas suivi la refonte) : ils ont été migrés ici à la main (codemod import/chanps + `genre`/`scanlator`/`status`). À refaire au prochain sync si `cursed` l'est aussi.
  - **CI publish** : les APK release ne sont plus signés qu'en v2/v3 (l'upstream a retiré `enableV1Signing`/`enableV2Signing`), donc plus de `META-INF` : `keytool -printcert -jarfile` ne trouvait plus l'empreinte et `Create repo.json` échouait. Le workflow passe par `apksigner verify --print-certs` (dernier champ après `: `, `$NF`) avec `keytool` en repli.
  - Validation : `CI=true ./gradlew compileDebugKotlin` → **BUILD SUCCESSFUL** ; `assembleDebug` OK sur les 11 modules custom/cursed.
  - **Pièges** :
    - `spotlessApply` à la racine flake en parallèle (`Could not read path build/spotless-clean/...`) : lancer **module par module** avec `--no-parallel`, ou rester en mode CI (`CI=true` → `spotlessCheck`).
    - Ne pas restaurer de modules upstream absents ici (`ar`, `es`, `id`, `ja`, `ko`, `pt`, `tr`, `vi`, `zh`) : voir la note du 28/11.
    - Aucune extension FR ajoutée/retirée upstream cette fois ; les 8 FR upstream non importées restent `banchanscan`, `blossomscans`, `chaostrad`, `dassouscan`, `hanabook`, `kanakonohast`, `onlyyaoiscantrad`, `onlyyuriscantrad`.

#### Maintenance Précédente (30 Novembre 2026)
- **État :**
- **État :**
  - Remotes : `yuzono/main` = `3e3ddba87b` (**66 commits** depuis le 28/11), `cursed/main` = `728635a04a` (inchangé).
  - **`core`** : `WebView.kt` (+26/−4) — `mixedContentMode` exposé et forcé à `MIXED_CONTENT_ALWAYS_ALLOW`, et `setUpMeasuring()` qui mesure la zone de `showToUser` dans un JS world dédié (Chromium 146+, `JS_INJECTION_IN_FRAME_AND_WORLD`) pour que les scripts de la page ne voient pas l'overlay (#21540, #21593).
  - **`lib-multisrc`** (4 thèmes possédés par le fork) : `madara` (chapitres verrouillés sautés, `WebShieldInterceptor`, liens `#`, i18n ar/tr, #21527/#21581), `hiper` (genres depuis le site, tRPC allégé, #21516), `kemono` (`KemonoDto.kt` → `Dto.kt`, favoris + pages zip, #21454), `loneseal` (API DreamTeams, `UnscrambleInterceptor`, #21460/#21595). Les thèmes `komikindo`, `rawspa`, `zing`, `zinmangaart` n'existent pas ici : inutiles.
  - **Toolchain** : Gradle `9.8.2 → 9.9.3`, AGP `9.5.0 → 9.5.3`.
  - **CI** : `CI_MAX_CHUNKS: 19` (élargit la taille de chunk au-delà de `CI_CHUNK_SIZE` si le nombre de chunks dépasserait la limite de runners) ; `zizmor-action` `0.8.1 → 0.9.2`.
  - **Index protobuf (nouveau format upstream)** : `index.proto` / `index_pb2.py` / `index_pb2.pyi` restaurés depuis l'upstream (champ `Index.iconUrl`, proto #5). `create-repo.py` publie désormais **`repo/index.json`** (proto-JSON : `name`, `badgeLabel`, `signingKey`, `contact`, `iconUrl`, `extensionList`, URLs absolues) **et `repo/index.pb`** (le même index en protobuf binaire gzippé, `mtime=0` pour rester déterministe — ~11 Ko contre ~130 Ko de proto-JSON), en plus de l'`index.min.json` legacy. `repo.json` est généré **avant** `create-repo.py` (l'en-tête de l'index est lu dedans) et `protobuf` est installé via pip dans l'étape `Create indexes`.
  - **Sources non importées (choix du fork)** : les 11 ajouts upstream de notre périmètre (`all/gaoqingpao`, `all/lezhin`, `all/toonsutra`, `all/hotcomics`, `en/clanmanhwa`, `en/harimangacouk`, `en/harimangauscom`, `en/kunmangacouk`, `en/manhwafan`, `en/toptoon`, `en/zinmangaart`) — le fork est FR-first et n'a que 4 modules `en` ; `en/zinmangaart` exigerait en plus un thème absent. **Aucune extension FR modifiée upstream** cette fois.
  - Validation : `./gradlew compileDebugKotlin` **BUILD SUCCESSFUL** (Gradle 9.9.3 + AGP 9.5.3).

#### Maintenance Précédente (28 Novembre 2026)
- **État :**
  - Remotes : `yuzono/main` = `54556b1406` (**48 commits** depuis le 24/11), `cursed/main` = `728635a04a` (inchangé).
  - **Périmètre réel du fork :** `src/` ne contient que `fr` (40), `all` (23) et `en` (4) — les 45 modules touchés upstream comprennent donc beaucoup de sources absentes ici (`ar`, `es`, `id`, `ja`, `ko`, `pt`, `tr`, `vi`, `zh`). **Ne restaurer que les modules déjà suivis** : un `git restore` sur un chemin absent ressuscite une extension partielle (dossier sans `build.gradle.kts`) et casse `loadAllIndividualExtensions()`.
  - **`core`** : `TurnstileHelper.kt` (overlay de check superposé à l'écran, #21415).
  - **`lib-multisrc`** : `inkstory` (UA fixe retiré + Anubis, #21478), `libgroup` (parsing `site_ids` #21449, domaines `api.mangalib.me` / `api.cdnrulib.link` #21395), `madara` (`chapterAjaxPaginatedParam` ouvrable, #21413), `mangabox` (domaine `saiyanmanga.com`, #21453), `mmlook` (chapitres via le reader desktop, #21509), `mmrcms` (domaine, #21441).
  - **Extensions resynchronisées :** `src/all/mangafire` (`versionCode = 41`, titres sans liens : `links` devient `JsonElement`, #21439), `src/en/manganelo` (`Manganato` déplacé sur `saiyanmanga.com`, `natomanga.com` passé en legacy, #21453).
  - **Non importés (choix du fork) :** les 2 sources ajoutées upstream (`en/dorotoons`, `vi/hentaibox`) et les 7 retirées pour cause de site mort (`ar/orcamanga`, `en/scansgg`, `en/topmanhuanet`, `en/yaoihot`, `id/lianscans`, `id/manhwalistorg`, `id/tooncubus`) — aucune n'existait localement.
  - **`src/fr/japscan` : exclue du sync.** Elle est désormais **100 % indépendante de son équivalent upstream** (voir la section *Extensions Custom*) : 48 commits upstream n'ont donc donné **aucune** modification FR.
  - **16 extensions FR importées depuis `yuzono/main`** (le fork passe de 40 à 56 modules FR) : `hotmanga`, `mangaplexe`, `komiko`, `comicstracker`, `punkrecords`, `yureiscan`, `crunchyscanunoriginal`, `japscanst`, `mangadraftst`, `sushiscanst`, `mangasoriginesst`, `universotakust`, `softepsilonscan`, `mangasoriginesfr`, `mangahubfr`, `epsilonscan`.
    - Thèmes `lib-multisrc` requis, déjà présents et identiques à l'upstream : `komiko` (hotmanga, komiko), `crunchyscanst` (les 6 « unoriginal »), `pam` (softepsilonscan, epsilonscan), `origines` (mangasoriginesfr), `madara` (mangahubfr).
    - `exclude_build.json` : **retrait** de `fr.epsilonscan`, `fr.mangahubfr`, `fr.mangasoriginesfr`, `fr.softepsilonscan` (sinon les APK ne sont ni construits ni publiés).
    - Sites : 6 en 200 direct (`hot-manga.fr`, `mangaplexe.com`, `komiko.io`, `comics-tracker.net`, `punkrecordz.com`, `yurei-scan.fr`) ; les 10 autres répondent **403 « Just a moment… » = challenge Cloudflare**, donc vivants (pas de DNS mort) et exploitables dans l'app.
  - Validation : `./gradlew compileDebugKotlin` **BUILD SUCCESSFUL** + `assembleDebug` OK sur les 16 nouvelles et sur `mangafire` / `manganelo`.
  - **Reste à importer (9 FR upstream) :** `banchanscan`, `blossomscans`, `chaostrad`, `dassouscan`, `hanabook`, `kanakonohast`, `onlyyaoiscantrad`, `onlyyuriscantrad`, `twatt`.

#### Maintenance Précédente (24 Novembre 2026)
- **État :**
  - Remotes : `yuzono/main` = `dc4572c0fa` (**207 commits** depuis le 16/11), `cursed/main` = `728635a04a` (inchangé). `origin` en SSH → préfixer `PATH=/run/current-system/sw/bin:$PATH git ...`.
  - **Supprimées (sites morts, retirées upstream et vérifiées) :** `src/fr/bananascan` (`harmony-scan.fr`, DNS KO), `src/fr/histoiredhentai` (`hhentai.fr`, DNS KO), `src/fr/sushiscanfr` (`sushiscan.fr`, connexion refusée).
  - `core`, `lib`, `lib-multisrc`, `compiler` : resynchronisés depuis `yuzono/main`.
  - **Nouvelle API `keiyoushi.source.SMangaUpdate`** (callback `{ manga, chapters }`, core #21272) : 6 extensions adaptées — `hitomi` (v44), `ehentai` (v2), `nhentai` (v2), `pururin` (v3) — qui viennent de `cursed` et utilisent encore l'ancienne classe de `extensions-lib` — plus `japscan` (v75) et `hentaipaw` (v11).
  - `lib/webviewpatch` (nouvelle lib upstream) **retirée** : inutilisée ici et son DSL `keiyoushiRuntime` n'existe pas dans notre build-logic.
  - **33 extensions resynchronisées** : 23 FR (`animesama`, `manganova`, `scanr`, `scanmanga`, `sushiscan`, `aniverse`, `bdplus`, `poseidonscans`, `rimuscans`, `ortegascans`…), 3 EN (`mangago`, `mangakakalot`, `manganelo`), 7 ALL (`akuma`, `hentai3`, `mangafire`, `mangaplus`, `mangamillion`, `pandachaika`, `hennojin`).
  - **Customs mis à jour :**
    - `src/all/niadd` : import upstream #21381 (listing original works) + #21347 (chapitre via le reader du site) ; **réapplication** de `CHAPTER_NUMBER_REGEX`, sélecteurs de repli et tri descendant. `versionCode = 8`.
    - `src/all/mangadex` : blocs BLC `hasAvailableChapters` réappliqués (préférence + filtre). `versionCode = 6`.
    - `src/all/mangaball` : préférence BLC branchée sur `TranslatedLanguageFilter` upstream. `versionCode = 8`.
    - `src/fr/japscan` : `@Source` conservé, `SMangaUpdate` migré, fetch API inchangée. `versionCode = 75`.
    - `src/all/hentaipaw` : `SMangaUpdate` + `Fetch.XHR`. `versionCode = 11`.
  - Validation : `./gradlew compileDebugKotlin` **BUILD SUCCESSFUL** + `assembleDebug` OK sur les 5 customs.
  - **Attention :** après un `git rm` d'extension, supprimer aussi le dossier résiduel (`rm -rf src/<lang>/<ext>`) — sinon `loadAllIndividualExtensions()` le charge et KSP échoue.
  - **Reste à importer (25 nouvelles FR upstream)** : `banchanscan`, `blossomscans`, `chaostrad`, `comicstracker`, `crunchyscanunoriginal`, `dassouscan`, `epsilonscan`, `hanabook`, `hotmanga`, `japscanst`, `kanakonohast`, `komiko`, `mangadraftst`, `mangahubfr`, `mangaplexe`, `mangasoriginesfr`, `mangasoriginesst`, `onlyyaoiscantrad`, `onlyyuriscantrad`, `punkrecords`, `softepsilonscan`, `sushiscanst`, `twatt`, `universotakust`, `yureiscan`.

#### Historique (31 Octobre 2026)

  - **Note environnement :** `origin` est en SSH (`git@cle-perso`). Dans un shell sans `ssh` au `PATH`, préfixer : `PATH=/run/current-system/sw/bin:$PATH git fetch origin`.
  - `core` : Synchronisé avec l'upstream — `Crypto.kt` étendu (+119 lignes, +46 dans `CryptoTest.kt`), `NextJs.kt` mis à jour (assemblage des chunks Next.js flight, + `NextJsTest.kt`), suppression de `reactFlight/ReactFlightDate.kt`.
  - `lib/` : Bibliothèques partagées déjà à jour (aucun diff). Bibliothèques fork-only conservées : `twocaptcha` (Japscan), `cryptoaes`, `seedrandom`, `zipinterceptor`, `cookieinterceptor`.
  - `lib-multisrc/` : Synchronisé intégralement avec l'upstream. Themes mis à jour : `hiper`, `iken`, `mangahub`, `moonlighttl`, `natsuid`, `vinetheme`, `aurora`, `comiciviewer`, `eromuse`, `initmanga`, `madara`, `mangabox`, `mangak`, `pam`. Ajout du thème `imperiomanhwa` (renommage upstream de `madaralegacy`). Thèmes orphelins supprimés : `clipstudioreader` (déplacé dans `lib/` upstream, inutilisé ici), `madaralegacy`, `gigaviewer/GigaViewerDto.kt`.
  - **Extensions resynchronisées depuis `yuzono/main` (surgical restore) :**
    - `src/fr/` : `astralmanga` (`versionCode = 1`), `fmteam` (ouverture des séries sous `/manga/` en WebView), `ortegascans` (`versionCode = 4`), `scanhentaimenu` (refonte X-Manga : `Dto.kt` + `Filters.kt` ajoutés), `toonfr` (parsing des dates de chapitres).
    - `src/en/` : `mangakakalot` (domaine `www.kakamanga.com`, `versionCode = 10`).
    - `src/all/` : `hentai3` (retrait des sources `fi`/`mo`, `versionCode = 6`), `mangafire` (filtrage par langue de la source), `pandachaika` (fix crash uploader null, retrait des langues vides).
  - **Extensions FR ajoutées depuis `yuzono/main` :** `scanreader` (thème `scanreader`, `https://scanreader.net`), `hentaiscanreader` (même thème, NSFW, `https://hentai.scanreader.net`), `aniverse` (`https://aniverse.fr`), `bdplus` (`https://bdplus.cc`), `mabrute` (thème `madara`, NSFW, `https://mabrute.com`), `scanmanga` (`https://m.scan-manga.com`, retirée de `exclude_build.json`). Validation : `compileDebugKotlin` OK sur les 6 modules.
  - **Nettoyage :**
    - `src/all/manga18me` : suppression du `Filters.kt` orphelin (l'extension est passée au thème `yiimadara`, qui fournit ses propres filtres) — aligne l'arbre sur l'upstream.
    - `src/fr/scansfr` et `src/fr/kiwiyascans` : **supprimées** (déjà retirées des upstreams, sites morts — `scansfr.com` refondu en Next.js sans l'API `api.scansfr.com/api/v1`, `kiwiyascans.com` en erreur Cloudflare 526). Ne pas les restaurer.
  - **Outillage de build :** Gradle wrapper `9.7.1 → 9.8.2`, AGP `9.3.2 → 9.4.1` (`gradle/libs.versions.toml`). `gradle-daemon-jvm.properties` (toolchain 21) et le build-logic Kotlin DSL locaux conservés.
  - **Extensions custom préservées (non écrasées) :** `src/fr/japscan`, `src/all/niadd`, `src/all/mangadex` (BLC), `src/all/mangaball` (BLC), `src/all/hentaipaw`.
  - `cursed` (`main`) : `src/all/nhentai`, `ehentai`, `hitomi`, `pururin` déjà conformes.
  - Validation du build : `PATH=/run/current-system/sw/bin:$PATH ./gradlew compileDebugKotlin` → `BUILD SUCCESSFUL` (exit 0, 2137 tâches, ~3 min) avec Gradle 9.8.2 + AGP 9.4.1. Seul avertissement : `SimpleDateFormat.tryParse` déprécié dans `scansfr` (préexistant).

#### Commandes Utiles
```bash
# 1. Mettre à jour les informations des dépôts distants
git fetch --all

# 2. Comparer les changements avant import
git diff main yuzono/main -- src/all/mangadex
git diff main cursed/main -- src/all/nhentai

# 3. Mettre à jour une extension standard (Surgical Update)
git restore --source=yuzono/main -- src/fr/mangakawaii
git restore --source=cursed/main -- src/all/nhentai

# 4. Ajouter une nouvelle extension depuis un parent
git restore --source=yuzono/main -- src/fr/nouvelle_extension
```

#### Aide-mémoire des Sources par Extension
| Extension | Source Remote | Chemin Source |
| :--- | :--- | :--- |
| **La majorité (FR/EN/ALL)** | `yuzono` | `src/...` |
| **nhentai** | `cursed` | `src/all/nhentai` |
| **ehentai** | `cursed` | `src/all/ehentai` |
| **hitomi** | `cursed` | `src/all/hitomi` |
| **pururin** | `cursed` | `src/all/pururin` |

### Extensions Custom / Modifiées (Ne pas écraser depuis l'upstream)
- **`src/fr/japscan`** : **100 % indépendante de l'upstream — ne JAMAIS la resynchroniser.**
  - Architecture fork en **6 fichiers Kotlin** (au lieu du pilotage WebView complet upstream) :
    - `TableLearning.kt` : récupère une seule fois par build de `reader.js` l'alphabet de substitution de 62 caractères via un hook `String.prototype.replace` en WebView.
    - `JapscanCrypto.kt` : déchiffre en Kotlin le payload de la page chapitre (balise custom + attributs `data-*` rotatifs + offset + alphabet + base64).
    - `HttpCapture.kt` : lecture des chapitres en HTTP direct (1 requête HTML + images CDN en parallèle) avec gestion fine du captcha (`CaptchaOutcome` : `Accepted`, `TooFast`, `Expired`, `Wrong`, `RateLimited`, `Unreadable`).
    - `CookieSync.kt` : synchronisation des cookies entre `CookieManager` WebView et `OkHttpClient` (clearance Cloudflare).
    - `ImageUtils.kt` : résolution automatique du captcha d'images en bandes (`Bitmap.getPixels`).
    - `Japscan.kt` : source principale (`versionCode = 86 // upstream: none`, numérotation fork découplée de l'upstream).
  - **Aucun `git restore --source=yuzono/main -- src/fr/japscan` : toute évolution Japscan se fait à la main, côté fork.** (L'upstream `#21711` du 07/12/2026 ne sert que de référence si Japscan refond son lecteur JS.)
- **`src/all/niadd`** : Modifiée pour corriger le formatage et l'ordre des chapitres (API `keiyoushi.source.model` depuis le 15/12/2026, champs camelCase) :
  - Parsing corrigé du nom de chapitre ciblant `span.chp-title` (évite de concaténer vues et date dans le titre).
  - Parsing étendu du numéro de chapitre (`CHAPTER_NUMBER_REGEX` gérant Vol/Volume, Ch/Chapitre, Capitulo).
  - Tri automatique descendant par `chapterNumber` dans `chapterListParse` pour corriger les chapitres mal ordonnés sur le site.
  - **Ne pas écraser aveuglément depuis `upstream`** sans préserver ces correctifs de tri et parsing.
- **`src/all/hentaipaw`** : Extension custom du fork (multi-langues, `versionCode = 12`) — l'upstream `yuzono` en a désormais une version minimaliste (`versionCode = 1`, lang `all` uniquement) : **ne pas l'écraser**, notre implémentation est bien plus complète (préférences, filtres, API).
- **`src/all/mangadex`** : Correctifs fork marqués `// BLC -->` / `// BLC <--` :
  - L'upstream a absorbé le filtre `hasAvailableChapters` (dans `Filters.kt`) mais **pas** la préférence par langue qui fixe son état initial : le bloc BLC est réappliqué sur `Filters.kt` (`createFilterList(..., hasAvailableChapters)` + `HasAvailableChaptersFilter(name, defaultState)`) et `MangaDex.kt` (switch dans `setupPreferenceScreen`, lecture de `HAS_AVAILABLE_CHAPTERS_PREF`).
  - `MDConstants.kt` et `MangaDexFilters.kt` n'existent plus (refonte upstream : `Dto.kt` + `Filters.kt` + `MangaDex.kt`).
  - **Conserver les blocs BLC lors de toute resynchro upstream.**
- **`src/all/mangaball`** : Correctifs fork marqués `// BLC -->` / `// BLC <--` :
  - Filtre « has available chapters » (`Filters.kt`) et logique associée dans `MangaBall.kt`.
  - **Conserver les blocs BLC lors de toute resynchro upstream.**

## Mandats Spécifiques pour Gemini
- Toujours vérifier `exclude_build.json` avant de se plaindre d'un build manquant.
- Ne jamais restaurer les extensions supprimées (Dynasty, etc.) sans confirmation explicite.
- Ne jamais écraser ou réinitialiser `src/all/niadd`, `src/all/mangadex`, `src/all/mangaball` ou `src/all/hentaipaw` avec l'upstream sans préserver leurs composants et correctifs custom (blocs `BLC`, tri/parsing Niadd, filtres HentaiPaw).
- **`src/fr/japscan` est 100 % fork : sortir du périmètre de toute synchro upstream.** Ne jamais lancer `git restore`/`git checkout yuzono/main` dessus, ne pas la compter comme « en retard », et ne pas la modifier pendant un sync — ses évolutions sont manuelles et propres au fork.
- `src/all/hentaipaw` est une extension 100 % fork : ne jamais la considérer comme « en retard » sur l'upstream ni la supprimer lors d'un nettoyage.
- Maintenir la compatibilité `repo.json` pour Komikku lors de chaque modification du workflow de build.
