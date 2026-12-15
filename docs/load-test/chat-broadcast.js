// 게시글 단체 채팅 부하 테스트 (k6, WebSocket)
// - 사용자 USERS명이 ROOM_SIZE명씩 방에 나뉘어 접속하고, 각자 SEND_EVERY_MS마다 메시지 1개를 보낸다.
// - 메시지 본문에 보낸 시각을 넣고, 같은 방 사람이 받은 시각과 비교해 전달 지연을 잰다.
// - 서버는 메시지를 DB에 저장한 뒤 방 전체(보낸 사람 포함)에 브로드캐스트한다.
// 실행 예:
//   docker run --rm -i -v "<이 폴더>:/scripts" -e USERS=1000 grafana/k6 run /scripts/chat-broadcast.js
import ws from 'k6/ws';
import { check, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import exec from 'k6/execution';

const BASE = __ENV.WS_URL || 'ws://host.docker.internal:8080';
const USERS = Number(__ENV.USERS || 200);
const ROOM_SIZE = Number(__ENV.ROOM_SIZE || 50);
const SEND_EVERY_MS = Number(__ENV.SEND_EVERY_MS || 5000);
const RAMP = __ENV.RAMP || '30s';     // 전원 접속까지 걸리는 시간
const HOLD = __ENV.HOLD || '5m';      // 전원 접속 뒤 유지 시간
const ROOM_BASE = Number(__ENV.ROOM_BASE || 50000);

const holdMs = parseDur(HOLD);
const rampMs = parseDur(RAMP);

export const options = {
  scenarios: {
    chat: {
      executor: 'ramping-vus',
      startVUs: 0,
      stages: [
        { duration: RAMP, target: USERS },
        { duration: HOLD, target: USERS },
      ],
      gracefulRampDown: '0s',
      gracefulStop: '30s',
    },
  },
  thresholds: {
    chat_delivery_ms: ['p(95)<500', 'p(99)<1000'],
    ws_connect_failed: ['count==0'],
  },
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
};

const deliveryMs = new Trend('chat_delivery_ms', true);   // 보낸 시각 → 받은 시각
const sent = new Counter('chat_sent');                    // 보낸 메시지 수
const received = new Counter('chat_received');            // 받은 메시지 수 (보낸 사람 자신 포함)
const expected = new Counter('chat_expected');            // 받아야 할 메시지 수 (보낼 때 방 인원 기준)
const connectFailed = new Counter('ws_connect_failed');
const serverErrors = new Counter('chat_server_error');

function parseDur(s) {
  const m = String(s).match(/^(\d+)(ms|s|m)$/);
  if (!m) return 0;
  return Number(m[1]) * ({ ms: 1, s: 1000, m: 60000 }[m[2]]);
}

export default function () {
  const vu = exec.vu.idInTest;                // 1부터
  const room = ROOM_BASE + Math.floor((vu - 1) / ROOM_SIZE);
  const url = `${BASE}/ws/chat/${room}`;
  // 모든 VU가 시나리오 끝 2초 전에 함께 나가도록, 접속한 순간부터 남은 시간만큼 머문다
  const endAt = exec.scenario.startTime + rampMs + holdMs - 2000;
  const stayMs = endAt - Date.now();
  if (stayMs < 10000) { sleep(Math.max(0, stayMs) / 1000 + 3); return; }  // 끝 무렵 재접속은 하지 않는다
  let roomCount = 1;
  // 닫기 5초 전부터는 보내지 않는다(끝날 때 떠나는 사람 때문에 생기는 가짜 유실을 막기 위해)
  const stopSendAt = Date.now() + stayMs - 5000;

  const res = ws.connect(url, {}, function (socket) {
    socket.on('open', function () {
      // 모두 같은 순간에 보내지 않도록 처음 보낼 때를 흩어 놓는다
      socket.setTimeout(function () {
        socket.setInterval(function () {
          if (Date.now() > stopSendAt) return;
          const payload = JSON.stringify({
            type: 'MESSAGE', postId: room, senderId: vu,
            content: `${Date.now()}|${vu}`,
          });
          socket.send(payload);
          sent.add(1);
          expected.add(roomCount);
        }, SEND_EVERY_MS);
      }, Math.random() * SEND_EVERY_MS);
      socket.setTimeout(function () { socket.close(); }, stayMs);
    });

    socket.on('message', function (data) {
      let msg;
      try { msg = JSON.parse(data); } catch (e) { return; }
      if (msg.type === 'STATUS') { roomCount = msg.count; return; }
      if (msg.error) { serverErrors.add(1); return; }
      if (msg.type === 'MESSAGE' && typeof msg.content === 'string') {
        const ts = Number(msg.content.split('|')[0]);
        if (ts > 0) deliveryMs.add(Date.now() - ts);
        received.add(1);
      }
    });

    socket.on('error', function () { serverErrors.add(1); });
  });

  if (!check(res, { 'ws 101': (r) => r && r.status === 101 })) connectFailed.add(1);
}
