# 협업 규칙

**모든 개발은 시작하기 전에 이슈로 범위를 잡습니다.**

## 흐름
1. **이슈 생성** — 상황에 맞는 템플릿을 고르고 범위(포함/제외)와 완료 조건을 적습니다.
2. **브랜치 생성** — `main`에서 바로 작업하지 않습니다.
3. **커밋** — 한국어로, `type: 요약 (#이슈번호)` 형식을 씁니다.
4. **PR** — 본문에 `Closes #이슈번호`를 적습니다.
5. **리뷰 후 `main`에 병합**합니다.

작업 중에 범위가 늘어나면 이슈를 고치거나 새 이슈를 만듭니다.

## 이슈 템플릿
| 템플릿 | 언제 |
|---|---|
| 기능 개발 | 새 기능, API 구현 |
| 버그 | 동작이 기대와 다를 때 |
| 리팩터링 | 동작을 바꾸지 않는 구조 개선 |
| 인프라 · 설정 | CI, Docker, DB 마이그레이션, R2, Nginx, 의존성 |
| 연동 요청 (A ↔ B) | 다른 도메인의 포트·API·데이터가 필요할 때 |
| 문서 · 조사 | 문서 작성, 기술 검증 |

## 브랜치 이름
`<type>/<이슈번호>-<짧은-설명>-<이름>`

```
feat/12-task-assignment-minyeong
chore/1-github-templates-minyeong
```

- `type`: `feat` `fix` `refactor` `chore` `docs` `spike`
- 설명과 이름은 영문 소문자와 `-`만 씁니다.

## 커밋 메시지
모든 커밋은 아래 컨벤션(Conventional Commits 기반)을 따릅니다. 설명은 한국어로 씁니다.

```
<type>(<scope>): <요약> (#이슈번호)

<본문: 무엇을 왜 바꿨는지>

- 주요 변경 항목
- 영향 범위와 주의점

Refs #이슈번호
```

| type | 뜻 |
|---|---|
| `feat` | 기능 추가 |
| `fix` | 버그 수정 |
| `refactor` | 동작을 바꾸지 않는 구조 개선 |
| `test` | 테스트 추가·수정 |
| `docs` | 문서 |
| `chore` | 설정·기타 작업 |
| `build` | 빌드, 의존성 |
| `ci` | CI 설정 |
| `style` | 동작과 무관한 포맷 |
| `perf` | 성능 개선 |

- `scope`는 선택이지만 되도록 적습니다: `task` `conversation` `complaint` `report` `agentrun` 같은 컨텍스트 이름, 또는 `spring` `ai` `github` `infra`
- 요약은 50자 안팎으로 쓰고 마침표를 붙이지 않습니다.
- **본문은 필수입니다.** 변경 이유, 주요 변경 항목, 영향 범위(DB 마이그레이션, API 계약 변경 등)를 적습니다. 한 줄은 72자 안팎에서 줄바꿈합니다.
- 이슈를 닫는 것은 PR의 `Closes #번호`가 하고, 커밋에는 `Refs #번호`를 씁니다.

### 논리적 단위로 나누기
- 커밋 하나에는 의도 하나만 담습니다.
- 기능 코드와 무관한 포맷 변경·리팩터링은 따로 커밋합니다.
- 각 커밋 시점에 빌드와 테스트가 깨지지 않아야 합니다.

### 예
```
feat(task): 담당 제안 수락 API 추가 (#12)

담당 후보가 제안을 수락해야 할 일이 시작되므로 수락 경로를 연다.

- 제안 상태를 수락으로 바꾸고 task_events에 이력을 남긴다
- version이 다르면 409 VERSION_CONFLICT로 거절한다

Refs #12
```

## DB 마이그레이션
Flyway를 씁니다. 위치는 `spring/src/main/resources/db/migration/`입니다.

```
V<yyyyMMddHHmm>__<a|b>_<설명>.sql
예: V202612131030__b_create_tasks.sql
```

- 순번(`V1`, `V2`) 대신 작성 시각을 씁니다. A와 B가 동시에 만들어도 번호가 겹치지 않습니다.
- `a|b`는 테이블을 소유한 도메인입니다. 설명은 영문 소문자와 `_`로 씁니다.
- 자기 도메인의 테이블만 만들고 바꿉니다.
- **`main`에 병합된 파일은 수정하지 않습니다.** 바꿀 것이 있으면 새 파일을 추가합니다.
- 상태값 문자열에는 `CHECK` 제약을 함께 둡니다.
- 스키마는 Flyway로만 바꾸고, JPA는 `ddl-auto=validate`로 확인만 합니다.

팀원별 로컬 DB 생성과 이력 비교는 [팀 공통 로컬 DB 안내](LOCAL_DATABASE.md)를 따른다. 같은 Git 커밋의 SQL을 적용하고, 이미 적용한 파일은 수정하지 않는다.

## 라벨
`type:*`은 템플릿이 자동으로 붙입니다. 나머지는 이슈를 만든 사람이 붙입니다.

| 라벨 | 뜻 |
|---|---|
| `type:feature` `type:bug` `type:refactor` `type:chore` `type:sync` `type:docs` `type:spike` | 작업 종류 |
| `domain:A` `domain:B` `domain:common` | 담당 도메인 |
| `priority:P0` `priority:P1` `priority:P2` | 우선순위. P0가 끝나기 전에는 P1에 손대지 않습니다 |
| `area:spring` `area:ai` `area:infra` | 코드 영역 |
