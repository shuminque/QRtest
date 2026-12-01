const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const projectRoot = path.resolve(__dirname, '../../..');
const helper = fs.readFileSync(path.join(projectRoot, 'src/main/resources/static/js/qr-returned-boxes.js'), 'utf8');
const pages = ['qr/saoma1.html', 'Inquire/GenerateAndPrintQR.html'];

function createPage(page, response, gapResponse = { ok: true, json: async () => [] }) {
    const requests = [];
    const alerts = [];
    const previews = [];
    const context = {
        document: { getElementById: () => ({ value: ' ZGCB ' }) },
        depositoryId: 2,
        fetch: async url => {
            requests.push(url);
            const selected = url.includes('/single-number-gaps') ? gapResponse : response;
            if (selected instanceof Error) throw selected;
            return selected;
        },
        layer: { alert: (message, options) => alerts.push({ message, options }) },
        alert: message => alerts.push({ message }),
        console: { error: () => {} },
        proceedToGenerateQRCode: boxText => previews.push({ boxText, type: 'whole' }),
        proceedToZeroGenerateQRCode: boxText => previews.push({ boxText, type: 'zero' })
    };
    vm.createContext(context);
    vm.runInContext(helper, context);
    const source = fs.readFileSync(path.join(projectRoot, 'src/main/resources/templates/pages', page), 'utf8');
    assert(source.includes('/static/js/qr-returned-boxes.js'), 'Page must load the shared helper');
    for (const name of ['preGenerateQRCodeByBoxText', 'preGenerateQRCodeByBoxTextForZero']) {
        const start = source.indexOf('function ' + name + '()');
        const end = source.indexOf('\n    function ', start + 10);
        vm.runInContext(source.slice(start, end), context);
    }
    return { context, requests, alerts, previews };
}

async function run() {
    for (const page of pages) {
        for (const type of ['whole', 'zero']) {
            const numbers = type === 'zero' ? ['1029', '1030', '1030'] : ['061', '062', '063'];
            const fixture = createPage(page, { ok: true, json: async () => numbers.map(boxNumber => ({ boxNumber })) });
            const generate = type === 'zero' ? fixture.context.preGenerateQRCodeByBoxTextForZero : fixture.context.preGenerateQRCodeByBoxText;
            const pending = generate();
            await new Promise(resolve => setImmediate(resolve));
            assert(fixture.requests[0].includes('boxType=' + type));
            assert(fixture.requests[0].includes('boxText=ZGCB'));
            assert(fixture.requests[0].includes('depositoryId=2'));
            assert(fixture.requests[1].includes('/single-number-gaps'));
            assert(fixture.requests[1].includes('boxType=' + type));
            assert.strictEqual(fixture.alerts.length, 1);
            assert(fixture.alerts[0].message.includes(type === 'zero' ? '1029、1030' : '061、062、063'));
            assert.strictEqual(fixture.previews.length, 0, 'Preview must wait until the alert closes');
            fixture.alerts[0].options.end();
            await pending;
            assert.deepStrictEqual(fixture.previews, [{ boxText: 'ZGCB', type }]);
        }

        const empty = createPage(page, { ok: true, json: async () => [] });
        await empty.context.preGenerateQRCodeByBoxTextForZero();
        assert.strictEqual(empty.alerts.length, 0);
        assert.strictEqual(empty.previews.length, 1, 'No candidate should open one preview directly');

        const gap = { iter: 1, missingNumber: '007', beforeNumber: '006', afterNumber: '008' };
        for (const returnedNumbers of [[], [{ boxNumber: '009' }]]) {
            const historical = createPage(page, { ok: true, json: async () => returnedNumbers },
                { ok: true, json: async () => [gap] });
            const pending = historical.context.preGenerateQRCodeByBoxText();
            await new Promise(resolve => setImmediate(resolve));
            assert.strictEqual(historical.alerts.length, 1, 'Combine return and gap reminders in one alert');
            assert(historical.alerts[0].message.includes('第1轮缺 007（006 → 008）'));
            assert.strictEqual(historical.alerts[0].message.includes('返库箱号：009'), returnedNumbers.length > 0);
            assert.strictEqual(historical.previews.length, 0);
            historical.alerts[0].options.end();
            await pending;
            assert.deepStrictEqual(historical.previews, [{ boxText: 'ZGCB', type: 'whole' }]);
        }

        const zeroGap = createPage(page, { ok: true, json: async () => [] }, {
            ok: true, json: async () => [{ iter: 2, missingNumber: '1002', beforeNumber: '1001', afterNumber: '1003' }]
        });
        const zeroPending = zeroGap.context.preGenerateQRCodeByBoxTextForZero();
        await new Promise(resolve => setImmediate(resolve));
        assert(zeroGap.alerts[0].message.includes('零箱历史跳号'));
        assert(zeroGap.alerts[0].message.includes('第2轮缺 1002'));
        zeroGap.alerts[0].options.end();
        await zeroPending;

        for (const response of [{ ok: false, status: 500 }, new Error('Offline'), { ok: true, json: async () => null }]) {
            const failed = createPage(page, response);
            await failed.context.preGenerateQRCodeByBoxTextForZero();
            assert.strictEqual(failed.previews.length, 0, 'A failed priority query must not silently generate');
            assert.strictEqual(failed.alerts.length, 1);
            assert(failed.alerts[0].message.includes('查询箱号提示失败'));
        }
        for (const gapResponse of [{ ok: false, status: 500 }, new Error('Offline'),
            { ok: true, json: async () => null },
            { ok: true, json: async () => [{ ...gap, iter: 'bad' }] }]) {
            const failed = createPage(page, { ok: true, json: async () => [] }, gapResponse);
            await failed.context.preGenerateQRCodeByBoxText();
            assert.strictEqual(failed.previews.length, 0);
            assert.strictEqual(failed.alerts.length, 1);
            assert(failed.alerts[0].message.includes('查询箱号提示失败'));
        }
        console.log('PASS ' + page + ': return/gap reminders, shared API parameters, alert ordering, empty lists and failures');
    }
}

run().catch(error => { console.error(error); process.exitCode = 1; });
