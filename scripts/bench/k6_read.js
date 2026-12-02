import http from "k6/http";
import { check } from "k6";
import { Trend } from "k6/metrics";

const BASE_URL = __ENV.BASE_URL || "http://127.0.0.1:18081";
const TOKENS = JSON.parse(open(__ENV.TOKENS_FILE)).tokens;

const listTrend = new Trend("list_first_ms", true);
const cursorTrend = new Trend("list_cursor_ms", true);
const searchTrend = new Trend("search_ms", true);
const versionsTrend = new Trend("versions_ms", true);

export const options = {
  vus: Number(__ENV.VUS || 50),
  duration: __ENV.DURATION || "30s",
  thresholds: {
    http_req_failed: ["rate<0.01"],
  },
};

function authHeaders(uid) {
  return { headers: { Authorization: `Bearer ${TOKENS[String(uid)]}` } };
}

export default function () {
  const r = Math.random();
  // 50%는 헤비 유저(user_id=1, 문서 10만 건), 50%는 일반 유저(2..50)
  const uid = Math.random() < 0.5 ? 1 : ((__VU + __ITER) % 49) + 2;

  if (r < 0.40) {
    const res = http.get(`${BASE_URL}/documents?size=20`, authHeaders(uid));
    listTrend.add(res.timings.duration);
    check(res, { "list 200": (x) => x.status === 200 });
  } else if (r < 0.65) {
    const first = http.get(`${BASE_URL}/documents?size=20`, authHeaders(uid));
    if (first.status === 200) {
      const nextCursor = first.json("nextCursor");
      if (nextCursor) {
        const res = http.get(
          `${BASE_URL}/documents?size=20&cursor=${encodeURIComponent(nextCursor)}`,
          authHeaders(uid)
        );
        cursorTrend.add(res.timings.duration);
        check(res, { "cursor 200": (x) => x.status === 200 });
      }
    }
  } else if (r < 0.85) {
    const res = http.get(
      `${BASE_URL}/documents?q=${encodeURIComponent("회의록")}&size=20`,
      authHeaders(uid)
    );
    searchTrend.add(res.timings.duration);
    check(res, { "search 200": (x) => x.status === 200 });
  } else {
    const res = http.get(`${BASE_URL}/documents/1/versions?size=20`, authHeaders(1));
    versionsTrend.add(res.timings.duration);
    check(res, { "versions 200": (x) => x.status === 200 });
  }
}
