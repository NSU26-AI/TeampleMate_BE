// 시간표 읽기 평가용 가상 이미지와 정답 JSON을 만든다(에브리타임 느낌의 HTML을 렌더링).
// 과목명·강의실은 모두 가상이며 개인정보가 없다. 정답(JSON)은 아래 events에서 그대로 나오므로 그림과 어긋나지 않는다.
//
// 실행(사용자 개발 PC 전용, 저장소 의존성 아님):
//   node make_fixtures.mjs <playwright 모듈이 있는 폴더> <chrome 실행 파일 경로>
// 출력: 이 파일과 같은 폴더에 case_*.png, case_*.json
import { createRequire } from 'node:module';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const require = createRequire(path.join(process.argv[2], 'x.js'));
const { chromium } = require('playwright');
const CELL = 64;          // 1시간 = 64px (실제 캡처는 약 131px, 비율만 같으면 된다)
const COL = 96;           // 요일 열 너비
const HEAD = 30;          // 요일 머리글 높이
const LABEL_W = 34;       // 왼쪽 시각 라벨 열

const THEMES = {
  dark:  { bg: '#121212', line: '#2b2b2b', text: '#e8e8e8', head: '#bbbbbb' },
  light: { bg: '#ffffff', line: '#e3e3e3', text: '#ffffff', head: '#555555', label: '#777777' },
};
const COLORS = ['#cf7064', '#a6c96e', '#6f8fcb', '#8e77c4', '#d99a5b', '#6fb6a6', '#c9ab5f', '#6bb27a'];

// events: [제목, 요일(1=월), 시작 HH:mm, 종료 HH:mm, 강의실]
const CASES = [
  { name: 'case_dark_12h', theme: 'dark', labels: '12h', from: 9, to: 18, days: 5, events: [
    ['데이터구조설계', 1, '09:00', '11:50', '가상관/101'],
    ['네트워크기초실습', 1, '13:00', '15:50', '가상관/204'],
    ['인공지능개론', 2, '10:00', '12:50', '가상관/310'],
    ['세미나', 2, '14:00', '14:50', '가상관'],
    ['소프트웨어공학', 3, '09:00', '12:50', '가상관/101'],
    ['운영체제론', 3, '14:00', '16:50', '가상관/205'],
    ['웹서비스설계', 4, '11:00', '13:50', '가상관/310'],
    ['선형대수학', 5, '14:00', '15:50', '가상관/102'],
  ]},
  { name: 'case_light_12h', theme: 'light', labels: '12h', from: 9, to: 18, days: 5, events: [
    ['컴퓨터구조', 1, '10:30', '11:45', '이공관/B101'],
    ['데이터베이스', 1, '13:00', '14:15', '이공관/B202'],
    ['알고리즘연습', 2, '09:00', '10:30', '이공관/B303'],
    ['기초통계학', 2, '15:00', '16:50', '인문관/201'],
    ['모바일앱개발', 3, '09:30', '12:20', '이공관/B101'],
    ['영어회화', 3, '13:00', '13:50', '인문관/105'],
    ['보안프로그래밍', 4, '10:00', '11:30', '이공관/B404'],
    ['이산수학', 5, '12:00', '14:50', '이공관/B202'],
  ]},
  { name: 'case_dark_24h', theme: 'dark', labels: '24h', from: 9, to: 18, days: 5, events: [
    ['시스템분석설계', 1, '09:00', '10:50', '가상관/301'],
    ['컴파일러개론', 1, '11:00', '12:50', '가상관/302'],
    ['딥러닝실습', 2, '13:30', '16:20', '가상관/401'],
    ['캡스톤디자인', 3, '09:00', '12:50', '가상관/501'],
    ['클라우드컴퓨팅', 3, '15:00', '17:50', '가상관/402'],
    ['정보보호개론', 4, '10:00', '11:50', '가상관/303'],
    ['기술문서작성', 4, '14:00', '15:30', '가상관/304'],
    ['컴퓨터그래픽스', 5, '11:00', '13:50', '가상관/305'],
  ]},
  { name: 'case_light_24h', theme: 'light', labels: '24h', from: 8, to: 16, days: 6, events: [
    ['이산구조', 1, '08:00', '09:50', '대학관/11'],
    ['프로그래밍언어론', 1, '10:00', '11:50', '대학관/12'],
    ['디지털논리회로', 2, '09:00', '11:50', '대학관/13'],
    ['객체모델링', 2, '13:00', '14:50', '대학관/14'],
    ['시스템보안', 3, '11:00', '12:50', '대학관/15'],
    ['창업과진로', 4, '08:30', '10:20', '대학관/16'],
    ['공개소프트웨어', 5, '14:00', '15:50', '대학관/17'],
    ['주말특강', 6, '09:00', '11:50', '대학관/18'],
  ]},
];

const DAYS = ['월', '화', '수', '목', '금', '토'];
const toMin = (t) => Number(t.slice(0, 2)) * 60 + Number(t.slice(3));
const labelOf = (h, mode) => (mode === '24h' ? String(h) : String(h > 12 ? h - 12 : h));

function html(c) {
  const t = THEMES[c.theme];
  const rows = c.to - c.from;
  const width = LABEL_W + COL * c.days;
  const height = HEAD + CELL * rows;
  let body = '';
  DAYS.slice(0, c.days).forEach((d, i) => {
    body += `<div class="h" style="left:${LABEL_W + i * COL}px;width:${COL}px">${d}</div>`;
    body += `<div class="v" style="left:${LABEL_W + i * COL}px"></div>`;
  });
  for (let r = 0; r <= rows; r++) {
    body += `<div class="l" style="top:${HEAD + r * CELL}px"></div>`;
    if (r < rows) body += `<div class="t" style="top:${HEAD + r * CELL + 3}px">${labelOf(c.from + r, c.labels)}</div>`;
  }
  const colorByTitle = new Map();
  c.events.forEach(([title, day, s, e, loc]) => {
    if (!colorByTitle.has(title)) colorByTitle.set(title, COLORS[colorByTitle.size % COLORS.length]);
    const top = HEAD + ((toMin(s) - c.from * 60) / 60) * CELL;
    const h = ((toMin(e) - toMin(s)) / 60) * CELL;
    body += `<div class="b" style="left:${LABEL_W + (day - 1) * COL + 1}px;top:${top}px;width:${COL - 2}px;height:${h}px;background:${colorByTitle.get(title)}">` +
      `<b>${title}</b><br><span>${loc}</span></div>`;
  });
  return `<html><body style="margin:0;background:${t.bg};font-family:'Apple SD Gothic Neo',sans-serif">
<style>
 .h{position:absolute;top:0;height:${HEAD}px;line-height:${HEAD}px;text-align:center;color:${t.head};font-size:13px}
 .l{position:absolute;left:${LABEL_W}px;right:0;height:1px;background:${t.line}}
 .v{position:absolute;top:0;bottom:0;width:1px;background:${t.line}}
 .t{position:absolute;left:0;width:${LABEL_W - 8}px;text-align:right;font-size:12px;color:${t.label ?? t.head}}
 .b{position:absolute;box-sizing:border-box;padding:3px 4px;overflow:hidden;font-size:11px;line-height:1.25;color:${t.text}}
 .b span{font-size:10px;opacity:.85}
</style>
<div style="position:relative;width:${width}px;height:${height}px">${body}
<div class="v" style="left:${width - 1}px"></div></div></body></html>`;
}

const browser = await chromium.launch({ headless: true, executablePath: process.argv[3] });
for (const c of CASES) {
  const rows = c.to - c.from;
  const page = await browser.newPage({ viewport: { width: LABEL_W + COL * c.days, height: HEAD + CELL * rows } });
  await page.setContent(html(c));
  await page.screenshot({ path: path.join(here, `${c.name}.png`) });
  await page.close();
  const events = c.events.map(([title, day, s, e, loc]) =>
    ({ title, dayOfWeek: day, startTime: s, endTime: e, location: loc }));
  fs.writeFileSync(path.join(here, `${c.name}.json`), JSON.stringify({ events }, null, 2) + '\n');
}
await browser.close();
