import { baseURL } from './config.js';
import { getToken } from './auth.js';

const el = id => document.getElementById(id);
const year = el('year-selector');
const month = el('month-selector');
const week = el('week-selector');
const date = el('log-date-selector');
const log = el('interaction-log');
const more = el('log-more');
const emojis = {
    happy: '😊 开心', neutral: '😐 平静', sad: '😢 难过', angry: '😡 生气',
    fear: '😨 害怕', disgust: '😣 厌恶', surprise: '😲 惊讶'
};
const describe = label => Object.hasOwn(emojis, label) ? emojis[label] : '未知';
let filter = 'year';
let chart;
let logPage = 1;
let logDate;

function logout() {
    localStorage.removeItem('token');
    location.replace('login.html');
}
el('logout-btn').onclick = logout;
if (!getToken()) logout();

async function get(path) {
    const response = await fetch(baseURL + path, {
        headers: { Authorization: 'Bearer ' + getToken() }
    });
    if (response.status === 401) logout();
    if (response.status === 404 && path === '/log/user/lastInteraction') return null;
    if (!response.ok) throw new Error('查询失败，请稍后重试。');
    return response.json();
}

async function loadLogs(reset) {
    if (reset) {
        if (!date.value) {
            log.textContent = '请选择日期。';
            more.classList.add('hidden');
            return;
        }
        logPage = 1;
        logDate = date.value;
        log.replaceChildren();
    }
    el('log-query-button').disabled = more.disabled = true;
    try {
        const rows = await get(`/api/emotion/all?date=${logDate}&page=${logPage}&page_size=50`);
        if (!rows.length && logPage === 1) log.textContent = '当天暂无记录。';
        for (const row of rows) {
            const card = document.createElement('article');
            card.className = 'bg-white p-4 rounded-lg shadow-md';
            for (const line of [
                row.timestamp.slice(11, 19) + ' · ' + describe(row.emotion_label),
                '您说：' + row.text,
                '建议：' + (row.suggestion || '暂无')
            ]) {
                const p = document.createElement('p');
                p.textContent = line;
                card.appendChild(p);
            }
            log.appendChild(card);
        }
        logPage++;
        more.classList.toggle('hidden', rows.length < 50);
    } catch {
        if (reset) log.textContent = '日志加载失败，请重新查询。';
        else more.textContent = '加载失败，点击重试';
    } finally {
        el('log-query-button').disabled = more.disabled = false;
    }
}

function updateWeeks() {
    const first = new Date(year.value, month.value - 1, 1);
    const days = new Date(year.value, month.value, 0).getDate();
    const count = Math.ceil((days + (first.getDay() + 6) % 7) / 7);
    week.replaceChildren();
    for (let n = 1; n <= count; n++) week.add(new Option(`第 ${n} 周`, n));
}
function message(text) {
    el('chart-message').textContent = text;
    el('chart-message').classList.toggle('hidden', !text);
    el('chart-container').classList.toggle('hidden', !!text);
    el('chart-container').classList.toggle('show', !text);
}

async function query() {
    if (!year.value) return message('暂无记录。');
    const params = new URLSearchParams({ filter, year: year.value });
    if (filter !== 'year') params.set('month', month.value);
    if (filter === 'week') params.set('week', week.value);
    el('query-button').disabled = true;
    try {
        const { data } = await get('/api/emotions/dominant?' + params);
        const labels = Object.keys(data).sort();
        if (!labels.length) return message('所选时段暂无记录。');
        message('');
        chart?.destroy();
        chart = new Chart(el('emotion-chart'), {
            type: 'line',
            data: {
                labels,
                datasets: [{
                    label: '各时段最常记录的情绪',
                    data: labels.map(key => describe(data[key].emotion_label)),
                    showLine: false, pointRadius: 6, backgroundColor: '#ec4899'
                }]
            },
            options: {
                scales: { y: { type: 'category', labels: [...Object.values(emojis), '未知'] } }
            }
        });
    } catch {
        message('趋势加载失败，请检查网络后重试。');
    } finally {
        el('query-button').disabled = false;
    }
}

for (const unit of ['year', 'month', 'week']) {
    el('btn-' + unit).onclick = () => {
        filter = unit;
        month.classList.toggle('hidden', filter === 'year');
        week.classList.toggle('hidden', filter !== 'week');
        updateWeeks();
    };
}
year.onchange = month.onchange = updateWeeks;
el('query-button').onclick = query;
el('log-query-button').onclick = () => loadLogs(true);
more.onclick = () => loadLogs(false);

async function init() {
    for (let n = 1; n <= 12; n++) month.add(new Option(n + ' 月', n));
    year.classList.remove('hidden');
    const [years, latest] = await Promise.all([get('/api/emotion-years'), get('/log/user/lastInteraction')]);
    for (const y of years) year.add(new Option(y, y));
    if (latest) {
        el('emotion-avatar').textContent = describe(latest.emotion_label).split(' ')[0];
        date.value = latest.timestamp.slice(0, 10);
        month.value = Number(date.value.slice(5, 7));
        updateWeeks();
        await loadLogs(true);
    }
    await query();
}
init().catch(() => message('看板加载失败，请刷新页面。'));
