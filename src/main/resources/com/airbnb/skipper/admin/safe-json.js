// Shared by the admin UI (index.html) and the state machine admin UI (statemachine_admin.ftl).
//
// JavaScript numbers hold integers exactly only up to Number.MAX_SAFE_INTEGER (2^53-1), but Java
// longs reach 2^63-1, so JSON.parse silently rounds larger ones (9007199254740993 becomes
// 9007199254740992). safeParseJson quotes bare integers above that limit so they parse as strings.
// String literals are matched first and left untouched, so digits inside string values are never
// rewritten, including escaped JSON such as "{\"orderId\":12345678901234567890}", where quoting the
// number would end the string early.
function safeParseJson(text) {
  var token = /"[^"\\]*(?:\\.[^"\\]*)*"|(?<![\w.+-])(-?\d{16,})(?![\w.])/g;
  return JSON.parse(text.replace(token, function(match, bigInt) {
    return bigInt !== undefined && Math.abs(Number(bigInt)) > Number.MAX_SAFE_INTEGER
      ? '"' + bigInt + '"'
      : match;
  }));
}
