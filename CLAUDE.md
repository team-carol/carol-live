# CLAUDE.md

carol live: 마이마이 플레이를 갤럭시 폰 하나로 유튜브 라이브하고, 녹화본을 클라우드에 올려 웹에서 구간만 잘라 받는 팀 캐롤 프로젝트.
사람용 설명·배포 절차는 `README.md`에 있음. 이 파일은 코드를 고칠 때 지켜야 할 것 위주.

## 구조

```
android/  Kotlin 앱 (com.teamcarol.live) — RootEncoder로 RTMP 송출 + 로컬 녹화 + 백그라운드 업로드
server/   Cloudflare Workers (Hono) + R2(영상) + D1(메타데이터) — 디스코드 로그인, 기기 업로드 API, Range 스트리밍
web/      React 19 + Vite + @team-carol/design-system — 드라이브형 녹화 목록, 브라우저 안 mp4 무손실 자르기
```

### android/app/src/main/java/com/teamcarol/live

| 파일 | 역할 |
|---|---|
| `LiveSession.kt` | 송출·녹화 파이프라인의 **유일한 소유자** (프로세스 단위 object). 액티비티는 preview를 붙였다 뗄 뿐 |
| `LiveService.kt` | camera·microphone 포그라운드 서비스. wake lock + Wi-Fi low-latency lock, 알림 갱신 |
| `MainActivity.kt` | UI만. `LiveSession.Listener`로 상태를 받아 `render()` |
| `StreamSettings.kt` | 설정 data class + SharedPreferences 저장 |
| `DeviceProbes.kt` | 후면 카메라 fps/노출 범위, USB 마이크 탐색, 배터리·발열 |
| `Recordings.kt` | `Movies/CarolLive` 저장, 저장공간 가드 (시작 2GB / 강제 종료 1GB) |
| `LiveSummary.kt` | 방송 결과 요약. `toWebJson()`이 서버·웹으로 감 |
| `Uploads.kt` | 페어링 설정, 업로드 큐, WorkManager `UploadWorker` (이어 올리기), 썸네일, 올린 뒤 폰에서 지우기(옵션, 서버 크기 = 로컬 크기일 때만) |
| `PairActivity.kt` | `carollive://paired` 딥링크 처리, nonce 검증 |
| `SummaryActivity.kt` / `SettingsActivity.kt` | 결과 요약 화면 / 설정 화면 |
| `Updates.kt` / `UpdateDialog.kt` | GitHub 최신 릴리스 확인(6시간 간격), 새 버전 안내 |
| `GameActivity.kt` | 마이크 원음에서 초당 버튼 클릭 수를 셈 → 녹화별로 잘라 업로드 때 `analysis`로 보냄. `MicEffects`가 감지기 → 리미터 순서로 묶음 |
| `ClickLimiter.kt` | 버튼 소리 줄이기 (끔/약/강). `tools/click-limiter.mjs`가 고정 세기 처리의 1:1 포트. 항상 마이크 경로에 있고(`setLevel`로 방송 중 변경), 한 번도 켜지 않았으면 버퍼를 그대로 통과시킴 |
| `SongSpotter.kt` | 실험: 방송 중 위쪽 모니터의 곡명을 몇 초마다 읽음(ML Kit 일본어 모델, 폰 안에서만). 곡 목록(앱에 든 `assets/song_titles.txt` + 하루 한 번 받는 `maimai.team-carol.com/api/aliases`의 원제목)과 대조해 두 번 연속 같으면 확정. 플레이 판(난이도 글자 아래에 ACHIEVEMENT나 달성률)이 보일 때만, 그 사이에 있는 줄만 후보로 봄 (곡 선택 화면·칭호 오인식 방지). 안 되는 이유는 화면 정보 줄에 그대로 보여 줌. 화면은 `LiveSession.grabFrame`으로만 받고, 방송에 얹는 것도 `LiveSession.setSongOverlay`로만 함. 얹은 카드도 받은 화면에 찍히므로 카드 영역(`cardRect`)의 글자는 버림. 기본 꺼짐 |
| `SongCard.kt` | 방송에 얹는 곡 카드 그리기(웹 `shorts/card.ts` 간단 카드의 포트: 자켓, 난이도, ST/DX, 곡명, 레벨)와 곡 표(`assets/song_cards.tsv` → 자켓 파일, 레벨). ST/DX가 다 있는 곡은 화면에서 읽은 레벨로 가리고, 못 가리면 비움 |
| `YouTubeChat.kt` | 방송 화면 유튜브 채팅. 서버 `/api/device/youtube/*`로 라이브 찾기·채팅 폴링. 화면이 보일 때만 돎. 앱이 만든 방송이면 `attach`로 받은 채팅 ID를 바로 씀(찾기 생략) |
| `YouTubeAccount.kt` | 유튜브 계정 방식(`StreamMode.ACCOUNT`): 서버의 `/api/device/youtube/account`·`/broadcasts`·`/broadcasts/:id/end` 호출, 폼의 마지막 값, 방송 끝내기 작업(`EndBroadcastWorker`, 네트워크가 있을 때 재시도) |
| `GoLiveActivity.kt` | 방송 시작 전 폼(프리셋·제목·설명·공개 범위). 방송을 만들어 `MainActivity`에 넘기기만 하고 카메라·인코더는 만지지 않음 |

### server/src, web/src

- `server/src/index.ts`: 모든 라우트. `/auth/*` (디스코드 OAuth, 기기 페어링), `/api/*` (웹, 세션 쿠키), `/api/device/*` (앱, 기기 토큰)
- `server/src/youtube.ts`: YouTube Data API v3 프록시 (채널 핸들 → 라이브 영상 → liveChatId, 채팅 메시지 정리)
- `server/src/google.ts`: 구글 OAuth(웹 방식)와 사용자 채널 쪽 YouTube 호출 (refresh token 암호화, 재사용 스트림, 방송 만들기·bind·끝내기, 썸네일). 라우트는 `index.ts`의 `/auth/youtube*`, `/api/youtube*`(웹), `/api/device/youtube/account|broadcasts`(앱)
- `server/src/pages.ts`: 페어링 완료/에러 HTML (carol.css 사용)
- `server/migrations/`: D1 스키마
- `web/src/lib/mp4trim.ts`: moov를 Range로 읽고 필요한 샘플 바이트만 받아 새 mp4를 씀 (재인코딩 없음)
- `web/src/lib/songs.ts`: 초당 클릭 수로 곡 구간 나누기(`findSongs`) + maimai 기록을 시간으로 맞추기(`matchPlays`). 기준값은 `web/test/fixtures/analysis-58min.json`(실제 58분 방송)과 `test/songs.test.ts`로 고정됨. 바꾸면 테스트가 통과해야 함
- `web/src/lib/chapters.ts`: 곡 목록 → 유튜브 설명란 챕터 (0:00 시작, 3개 이상, 10초 이상 규칙)
- `web/src/lib/shorts/`: 곡 구간 → 쇼츠 mp4. 수치·색·벡터는 전부 Figma mai-log 파일에서 옴
  - `design.ts`: 에디터가 바꾸는 설정(`ShortsDesign`: 요소별 표시·모양·위치·크기, 파란 배경, 그라데이션 세기, 영상 높이·좌우·확대), 프리셋, 저장값 정리(`cleanDesign`), 카드 위치 → 배경 판·영상 창 계산(`frameGeometry`), 끌 때 맞춤선(`snapBox`), 이름 붙여 저장한 구성(`cleanSaved`/`withSaved`). 순수 함수, node 테스트
  - `layout.ts`: 설정 → 오버레이(`buildLayout`)와 `drawFrame`. 미리보기와 인코더가 같은 함수로 그림. 요소별 상자(`boxes`)를 같이 돌려줘서 에디터가 고르고 끌 때 씀
  - `card.ts`(곡 카드: 간단 = 자켓·난이도·ST/DX·곡명·레벨 / 원본 = Figma 카드 그대로 성적 줄 포함), `stats.ts`(영상 위 달성률과 랭크·마크: 넷 이미지 또는 글자, 글자 뒤 그라데이션), `profile.ts`(프로필 카드: 레이팅 틀은 Figma, 단·클래스는 maimai DX NET 이미지이고 못 받거나 배지를 고르면 Figma 배지), `draw.ts`(공통 캔버스 도구)
  - `images.ts`: maimai DX NET 이미지 경로와 번호 → 단/클래스/레이팅 색 (순수 함수, node 테스트)
  - `render.ts`: mediabunny로 디코드 → 오버레이 얹기 → H.264 인코드, 오디오는 복사. 편집 화면에서 필요할 때만 불러옴
- `web/src/lib/maimaiLabels.ts`: 난이도·랭크·FC/AP 라벨과 게임 색(`@team-carol/design-system/game`). node 테스트에서도 불러오게 번들러 전용 import 금지
- `web/src/lib/maimaiScrape.js`: maimai DX NET 기록 페이지에서 도는 북마클릿 본체 (순수 JS, 다른 파일 import 금지). 그 사이트 HTML에 기대고 있음. `scrapeMaimaiRecord`(플레이 기록) + `scrapeMaimaiProfile`(플레이어 데이터 페이지의 프로필). 고치면 사용자가 북마크를 다시 등록해야 반영됨
- `web/src/pages/`: `DrivePage`(목록), `EditorPage`(곡 목록 + 자르기), `ShortsCard`(쇼츠 에디터: 미리보기에서 요소 고르기·끌기, 요소 목록, 고른 요소 설정, 인코딩. 실행 취소 기록은 `setDesign` 하나를 거침. 구성은 localStorage `carol.shorts`, 저장한 구성은 `carol.shortsSaved`), `ProfileEditor`(프로필 직접 수정), `MaimaiPage`(기록 연결 안내 + `/import`), `YoutubePage`(채널 연결 + 방송 프리셋, 썸네일은 `lib/thumbnail.ts`로 2MB 안에 맞춤), `DevicesPage`, `LoginPage`
- `web/src/api.ts`: 서버 타입·호출. `web/src/router.ts`: pathname 기반 간단한 라우터 (워커가 SPA fallback으로 index.html을 줌)

## 명령어

```bash
# android (RootEncoder를 android/RootEncoder에 먼저 받아둬야 함, gitignore 됨)
cd android && ./gradlew :app:assembleDebug        # Windows: .\gradlew.bat

# web
cd web && npm ci && npm run build                  # tsc --noEmit + vite build
cd web && SAMPLE_DIR=<mp4 폴더> npm test           # mp4trim 테스트 (ffmpeg/ffprobe 필요)

# server
cd server && npm ci && npm run typecheck
cd server && npm run db:migrate:local && npm run dev   # .dev.vars에 DEV_LOGIN=1 (README 참고)
```

CI(`.github/workflows/ci.yml`)는 PR과 main 푸시에서 android debug 빌드, web 빌드, server typecheck를 돌림. 고친 뒤 이 셋이 통과해야 함.

## 지켜야 할 것

### 디자인

- UI는 전부 [Carol Design System](https://github.com/team-carol/carol-design-system)을 씀
- android: 색·모서리·간격·글자 크기 hex/값은 `res/values/carol_tokens.xml`에만 있음. 레이아웃·drawable·코드는 `@color/crl_*`, `@dimen/crl_*`, `Crl.*` 스타일만 씀
- web: 가능하면 `@team-carol/design-system` React 컴포넌트를 씀. `app.css`에는 `var(--crl-*)` 토큰만 쓰고 생 색상값을 넣지 않음
- 폰트는 Pretendard. 화면 문구는 한국어
- 사용자가 읽는 문장(앱·웹·서버 안내와 오류 문구, README)은 합니다체(~입니다/~습니다, 부탁은 ~해 주세요, 확인은 ~할까요?)로 씀. 버튼·태그·상태 같은 짧은 라벨(`저장됨`, `연결됨`, `기록 없음`)은 그대로 둠. 이 파일과 커밋·PR은 지금 말투 그대로

### android

- 카메라·인코더·RTMP는 `LiveSession`만 만지게 함. 액티비티가 꺼지거나 화면이 꺼져도 방송은 계속돼야 함 (뒤로 가기도 방송 유지)
- `targetSdk = 34`는 일부러 고정. 35 이상은 edge-to-edge 강제, 37은 로컬 네트워크 권한 때문에 올리기 전 확인 필요
- RootEncoder는 maven이 아니라 included build (`settings.gradle.kts`). 버전을 바꾸면 `ci.yml`과 `release.yml`의 `ROOTENCODER_SHA` 두 곳을 같이 바꿈
- 버전: 릴리스는 태그에서 `versionName`, run number에서 `versionCode`를 받음. `build.gradle.kts` 기본값은 로컬 빌드용

### 앱 ↔ 서버 ↔ 웹 계약

- `LiveSummary.toWebJson()` 키와 `web/src/api.ts`의 `LiveSummary` 타입은 같이 바꿈
- `GameActivity.toAnalysisJson()`(`clicksPerSecond`: 1초 1바이트 base64)와 `api.ts`의 `RecordingAnalysis`도 같이 바꿈. 곡 나누는 규칙은 웹에만 둠 (앱 릴리스 없이 고칠 수 있게)
- 쇼츠 카드의 모양(`shorts/card.ts`)은 Figma mai-log 카드가 기준. 카드 색은 영상에 얹는 그림이라 `--crl-*` 토큰이 아니라 `card.ts` 상수에 둠 (난이도 색은 디자인 시스템 game 토큰)
- 프로필은 `maimai_profiles` 테이블(사용자당 하나, JSON). `POST /api/plays`가 `profile`을 같이 받아 검사한 뒤 저장하고 `GET /api/maimai/profile`로 읽음. 손으로 고친 값은 `PUT /api/maimai/profile`(같은 검사). 모양은 `api.ts`의 `MaimaiProfile`
- maimai 기록은 `plays` 테이블(사용자별, `(played_at, track, title)`로 중복 없음). 녹화 상세 API가 녹화 시간 앞 5분~뒤 10분의 기록을 같이 내려줌
- 유튜브 계정 방송: 앱은 `POST /api/device/youtube/broadcasts`(`{title, description?, privacy?, presetId?}`)의 응답 `{id, rtmpUrl, rtmpsUrl, key, liveChatId, watchUrl, thumbnail}`로 송출함. `YouTubeAccount.kt`와 같이 바꿈. 오류는 `{error: 코드, message: 한국어 문장}`이고 앱·웹은 `message`를 그대로 보여 줌
- 방송은 `enableAutoStop: false`로 만듦(재연결해도 같은 방송). 그래서 끝내기는 앱(`LiveSession.streamEnded` → `EndBroadcastWorker`)과 서버(다음 방송을 만들 때 `youtube_broadcasts`에 남은 것 정리)가 책임짐. 둘 중 하나를 빼면 방송이 채널에 계속 떠 있게 됨
- 방송 중에 바꿀 수 있는 설정은 `LiveSession.adjust`가 받는 것뿐(버튼 소리 세기, 곡 카드 표시·위치·크기). 파이프라인을 다시 만들어야 하는 설정을 여기에 넣지 않음. 설정 화면의 저장(`SettingsActivity.save`)은 곡 카드 위치·크기를 건드리지 않고 그대로 둠
- 방송 곡 카드(`SongCard.kt`)의 모양은 웹 `shorts/card.ts` 간단 카드와 같이 바꿈. 영상에 얹는 그림이라 색은 `carol_tokens.xml`이 아니라 `SongCard.kt` 상수에 둠 (난이도 색은 디자인 시스템 game 토큰 값)
- `assets/song_titles.txt`, `song_cards.tsv`는 `tools/build-song-data.mjs`가 만듦. 손으로 고치지 않음
- 프리셋의 `{date}`는 앱이 바꿈(`YouTubeAccount.fillDate`). 웹 안내 문구(`YoutubePage`)와 같이 바꿈
- 업로드 조각 크기는 서버(`PART_SIZE`)가 정해서 내려줌. 앱은 받은 `partSize`를 씀. `/api/device/*` 응답 모양을 바꾸면 `Uploads.kt`도 같이 고침
- 이미 배포된 앱이 있으니 기기 API는 하위 호환을 유지함 (필드 추가는 OK, 이름 변경·삭제는 피함)
- D1 스키마 변경은 `server/migrations/000N_*.sql` 새 파일로. 이미 있는 마이그레이션은 고치지 않음
- 저장 한도(`STORAGE_CAP_BYTES`, 기본 100GB)를 넘으면 팀 전체에서 가장 오래된 녹화부터 지움 (`makeRoom`)

### 보안

- `android/keystore.properties`, `*.jks`, `server/.dev.vars`는 절대 커밋하지 않음 (`.gitignore`에 있음)
- `DEV_LOGIN=1`은 로컬 전용. `wrangler.jsonc` vars나 운영 secret에 넣지 않음
- 운영 주소는 `https://live.team-carol.com` 하나 (`workers_dev: false`). OAuth redirect와 페어링 주소가 요청 origin에서 만들어지기 때문
- `DISCORD_CLIENT_SECRET`, `ALLOWED_DISCORD_IDS`(팀원 디스코드 ID), `YOUTUBE_API_KEY`, `GOOGLE_CLIENT_ID`, `GOOGLE_CLIENT_SECRET`은 `wrangler secret`으로만 넣음. 공개 레포라 `wrangler.jsonc`에 쓰지 않음. 유튜브 키를 앱에 넣지 않음

### 유튜브 할당량

- YouTube Data API는 하루 10,000 단위를 팀 전체가 같이 씀. 채팅 폴링 1번 = 5 단위, `search.list`는 하루 100번 제한
- 그래서 채팅은 방송 중 + 앱 화면이 보일 때만 불러오고, 조용하면 12초 간격으로 늦춤. 폴링 간격을 줄이거나 화면 꺼진 상태에서 불러오게 바꾸지 않음
- 라이브 찾기는 업로드 목록(2 단위)을 먼저 보고, `search.list`는 세 번에 한 번(`deep=1`)만 씀
- 계정 방송은 만들고 끝내는 데 5 단위쯤(liveStreams·liveBroadcasts 호출은 1 단위씩), `thumbnails.set`은 50 단위. 프리셋 목록·채널 확인은 D1만 읽고 할당량을 쓰지 않게 둠
- 유튜브 스트림 키는 폰 앱 설정에만 저장됨. 코드·로그·이슈에 남기지 않음. 유튜브 계정 방식의 키는 서버가 방송을 만들 때 읽어 응답으로만 넘기고(D1·로그에 남기지 않음), 앱은 `LiveSession.Broadcast`로 메모리에만 둠
- 구글 refresh token은 D1 `youtube_links`에 AES-GCM으로 암호화해 둠(열쇠는 `GOOGLE_CLIENT_SECRET`에서 만듦). 어떤 API 응답에도 넣지 않음. 범위는 `youtube.force-ssl` 하나이고 넓히지 않음
- `GOOGLE_OAUTH_BASE`, `YOUTUBE_API_BASE`, `YOUTUBE_UPLOAD_BASE`는 로컬에서 `tools/fake-google.cjs`로 돌려 볼 때만 씀. 운영에 넣지 않음
- 기기 토큰은 서버에 sha256 해시로만 저장. 페어링은 앱이 만든 nonce가 돌아와야만 받아들임
- 웹 API는 항상 로그인한 사용자 본인의 녹화만 돌려줌 (`user_id` 조건 빠뜨리지 않기). maimai 기록(`plays`)도 마찬가지
- maimai DX NET 로그인 정보는 다루지 않음. 북마클릿은 사용자가 보고 있는 기록 페이지의 DOM과, 같은 사이트의 플레이어 데이터 페이지(프로필)만 읽고, 데이터는 URL fragment로 `/import`에 넘김. 읽는 범위를 넓히면 `MaimaiPage`의 안내 문구도 같이 고침
- `/api/maimai/img/*`는 maimai DX NET 이미지 중계. 정해진 경로(`Music/`, `Icon/`, `playlog/`, `course/`, `class/`, `music_*`, `diff_*`의 png)만 통과시키고 로그인한 사용자만 씀. 아무 주소나 받아오게 넓히지 않음. 앱(기기 토큰)은 `/api/device/maimai/img/Music/*`로 자켓만 받음.
  게임 이미지는 레포에 넣지 않고 그때그때 받아옴

## 릴리스

- main에 머지 → Actions의 Release를 `Run workflow`(버전 입력, 폰에서도 됨) 또는 `git tag vX.Y.Z && git push origin vX.Y.Z` → `release.yml`이 서명된 APK를 GitHub Releases에 올림
- 서버·웹은 main에 `server/`·`web/` 변경이 들어오면 `deploy.yml`이 D1 마이그레이션 + `wrangler deploy` (Secret `CLOUDFLARE_API_TOKEN`). 수동 배포는 필요 없음
- 앱은 `releases/latest`의 첫 `.apk` 에셋을 새 버전으로 봄. 에셋 이름 패턴(`carol-live-vX.Y.Z.apk`)을 바꿔도 `.apk`로 끝나야 함
- 서명 Secret 4개(`ANDROID_KEYSTORE_BASE64` 등)는 이미 등록돼 있음

## 작업 방식

- 커밋 메시지: `feat: …`, `fix: …`, `ci: …`, `chore: …` + 한국어 요약
- 기능은 브랜치 → PR → CI 통과 후 main 머지
- 개발 PC는 Windows 노트북 (PowerShell, Android Studio 없이 command-line SDK + 무선 adb). 테스트 폰은 갤럭시 S25, DJI Mic Mini 수신기를 USB-C로 꽂아 씀
