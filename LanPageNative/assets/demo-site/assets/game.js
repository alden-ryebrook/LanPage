(function () {
  var target = 0, tries = 0;
  var msg = document.getElementById('msg');
  var guess = document.getElementById('guess');
  function reset() { target = Math.floor(Math.random() * 100) + 1; tries = 0; msg.textContent = '新的一局开始了，猜一个 1–100 的数字吧'; guess.value = ''; }
  document.getElementById('go').addEventListener('click', function () {
    if (!target) reset();
    var v = parseInt(guess.value, 10);
    if (!(v >= 1 && v <= 100)) { msg.textContent = '请输入 1–100 的整数'; return; }
    tries++;
    if (v === target) msg.textContent = '\u592a\u5389\u5bb3\u4e86\uff01\u7528\u4e86 ' + tries + ' \u6b21\u5c31\u731c\u4e2d\u4e86\uff0c\u70b9\u300c\u91cd\u65b0\u5f00\u59cb\u300d\u518d\u6765\u4e00\u5c40';
    else if (v < target) msg.textContent = '\u5c0f\u4e86\uff0c\u5df2\u7ecf\u731c\u4e86 ' + tries + ' \u6b21';
    else msg.textContent = '\u5927\u4e86\uff0c\u5df2\u7ecf\u731c\u4e86 ' + tries + ' \u6b21';
  });
  document.getElementById('reset').addEventListener('click', reset);
  reset();
})();
