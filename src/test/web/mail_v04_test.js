// Run from gator-mail after ./gradlew selfTest -PuiFixtureDir=/tmp/mail-fixtures
// NODE_PATH=$(npm root -g) node src/test/web/mail_v04_test.js /tmp/mail-fixtures
const {chromium, firefox} = require('@playwright/test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const fixtures = process.argv[2];
const web = process.env.GATOR_MAIL_WEB || 'web';

async function check(engine) {
    const browser = await engine.launch(engine === chromium && process.env.CHROME_BIN
        ? {executablePath:process.env.CHROME_BIN} : {});
    try {
        const p = await browser.newPage({viewport:{width:1366,height:768}});
        p.setDefaultTimeout(3500);
        const errors = [], posts = [], images = [];
        let delaySeen;
        p.on('pageerror', error => errors.push(String(error)));
        await p.route('**/*', async route => {
            const request = route.request(), url = new URL(request.url());
            const name = url.pathname;
            if (name === '/gator-mail/api/scanner/web/config') return route.fulfill({json:{context:'/gator-mail'}});
            if (name === '/gator-mail/mail') {
                if (request.method() === 'POST') {
                    const data = new URLSearchParams(request.postData());
                    posts.push(data);
                    if (data.get('flag') === 'seen') await delaySeen;
                    return route.fulfill({json:{1:{starred:true,files:true,bytes:1024,excerpt:'Aviso de entrega'}}});
                }
                if (url.searchParams.get('action') === 'htmlContent') {
                    return route.fulfill({path:path.join(fixtures,'html-content.html'),
                        contentType:'text/html;charset=UTF-8',
                        headers:JSON.parse(fs.readFileSync(path.join(fixtures,'html-content-headers.json'),'utf8'))});
                }
                if (url.searchParams.get('action') === 'mailImage') {
                    images.push(url);
                    return route.fulfill({path:path.join(fixtures,'safe-image.png')});
                }
                if (url.searchParams.get('action') === 'readerPanel') {
                    const uid = url.searchParams.get('uid');
                    if (uid === '4') await new Promise(resolve => setTimeout(resolve,350));
                    const markup = fs.readFileSync(path.join(fixtures,'panel.html'),'utf8')
                        .replace('id="mail-reader-panel" data-uid="1"', 'id="mail-reader-panel" data-uid="'+uid+'"');
                    return route.fulfill({body:markup,contentType:'text/html;charset=UTF-8'});
                }
                const sample = url.searchParams.get('sample') || 'message';
                assert.match(sample,/^[a-z-]+$/);
                return route.fulfill({body:fs.readFileSync(path.join(fixtures,sample+'.html')),
                    contentType:'text/html;charset=UTF-8',headers:{'Content-Security-Policy':
                        "default-src 'self'; style-src 'self'; script-src 'self'; img-src 'self' data:; object-src 'none'"}});
            }
            const relative = name.replace(/^\/gator-mail\//,'');
            const candidates = name.startsWith('/elib/') ? ['../../internal/lib/external'+name.slice(5),
                '../../internal/lib'+name.slice(5)] : [path.join(web,relative),path.join('web',relative),
                path.join('../gator-lib-web-resources/src/META-INF/resources',relative)];
            if (relative === "assets/pool.js") candidates.unshift(process.env.GATOR_POOL_ENGINE || "../../internal/lib/js/pool.js");
            const file = candidates.find(file => fs.existsSync(file) && fs.statSync(file).isFile());
            return file ? route.fulfill({path:file}) : route.fulfill({status:404,body:''});
        });
        const open = async sample => {
            await p.goto('https://mail.test/gator-mail/mail?sample='+sample);
            if (await p.isVisible('.swal2-confirm')) await p.click('.swal2-confirm');
        };
        const click = selector => p.locator(selector).first().click();
        const gets = [];
        p.on('request', r => {
            const u = new URL(r.url());
            if (r.isNavigationRequest() && r.frame() === p.mainFrame() && u.pathname.endsWith('/mail')) gets.push(u.searchParams);
        });
        const panels = [];
        p.on('request', r => {
            const params = new URL(r.url()).searchParams;
            if (params.get('action') === 'readerPanel') panels.push(params);
        });
        await open('inbox');
        assert(await p.isVisible('[data-pool-id="mail.mail"] tr[data-id="1"]'));
        await p.waitForSelector('#mail-reader-panel[data-uid="1"]');
        assert.equal(panels.length,1);
        assert.equal(panels[0].get('peek'),'1');
        assert(!gets[0].has('action'));
        const before = gets.length;
        await p.dblclick('tr[data-id="2"] .v-open');
        await p.waitForSelector('#app.full #mail-reader-panel[data-uid="2"]');
        assert.equal(gets.length,before);
        assert.equal(panels.length,2);
        assert(!panels[1].has('peek'));
        await click('[data-do=back]');
        await click('tr[data-id="3"] .subject');
        await p.waitForSelector('#mail-reader-panel[data-uid="3"]');
        assert(await p.isVisible('.pool'));
        assert.equal(gets.length,before);
        await click('[data-mode=a]');
        await open('inbox');
        assert.equal(panels.length,3);
        await click('[data-mode=c]');
        await p.waitForSelector('#mail-reader-panel[data-uid="1"]');
        await click('tr[data-id="4"] .subject');
        await click('tr[data-id="5"] .subject');
        await p.waitForSelector('#mail-reader-panel[data-uid="5"]');
        await p.waitForLoadState('networkidle');
        assert.equal(await p.getAttribute('#mail-reader-panel','data-uid'),'5');
        assert.equal(posts.length,0);
        await click('.pool .star');
        await p.waitForSelector('.pool .star[data-known="1"]');
        assert.deepEqual(posts.map(form => form.get('action')),['poolDetails','messageFlag']);
        assert.deepEqual(posts[0].getAll('uid'),['1']);
        assert.equal(posts[1].get('value'),'0');
        await click('.v-side a[data-folder="INBOX"]');
        assert.equal(gets.at(-1).get('folder'),'INBOX');
        assert(!gets.at(-1).has('action') && !gets.at(-1).has('nav'));
        assert.equal(posts.length,2);
        await click('[data-sort=when]');
        assert.equal(await p.locator('tr[data-id]').first().getAttribute('data-id'),'20');
        await click('.v-side a[data-folder="Sent"]');
        assert.equal(gets.at(-1).get('folder'),'Sent');
        assert.equal(gets.at(-1).get('action'),'refresh');
        await p.waitForURL(url => !url.searchParams.has('action'));
        await p.reload();
        assert(!gets.at(-1).has('action'));
        await open('inbox');
        await click('[data-do=filter]');
        await p.fill('#v-filter [name=matchFrom]','Ana');
        await p.press('#v-filter [name=matchFrom]','Enter');
        await p.waitForURL(/matchFrom=Ana/);
        assert(!gets.at(-1).has('action'));
        await click('#v-search [data-do=show]');
        assert.equal(gets.at(-1).get('action'),'refresh');
        assert.equal(gets.at(-1).get('matchFrom'),'Ana');
        await p.waitForURL(url => !url.searchParams.has('action'));
        posts.length = 0;
        await open('message');
        await p.waitForSelector('.has-file .star.on');
        assert.equal(posts[0].get('action'),'poolDetails');
        assert.equal(posts[0].getAll('uid').length,20);
        assert.equal(posts[0].get('csrf'),'csrf-token');
        assert(await p.locator('.brand img').evaluate(img => img.naturalWidth > 0));
        const bounds = await p.locator('.scroller').boundingBox();
        const tenth = await p.locator('tr[data-id]').nth(9).boundingBox();
        assert(tenth.y + tenth.height <= bounds.y + bounds.height + 1);
        await click('[popovertarget=preferences]');
        assert.equal(await p.locator('#preferences a:visible').count(),3);
        await p.keyboard.press('Escape');
        await click('[data-mode=a]');
        assert(!await p.isVisible('.reader'));
        await click('[data-mode=b]');
        assert((await p.locator('.reader').boundingBox()).x > 500);
        await click('[data-mode=c]');
        await click('[data-do=expand]');
        assert(!await p.isVisible('.pool'));
        await click('[data-do=back]');
        await click('[data-do=columns]');
        await click('#v-columns [name=files]');
        await click('[data-do=columnsApply]');
        assert(!await p.isVisible('.pool .files'));
        await click('.mail-message-select');
        assert(await p.isVisible('.bulk'));
        await p.locator('.mail-message-select').nth(1).check();
        await click('#mail-delete-selected');
        await p.waitForSelector('.swal2-popup');
        for (const action of ['.swal2-confirm', '.swal2-cancel']) {
            const button = p.locator(action);
            const color = () => button.evaluate(el => getComputedStyle(el).color);
            assert.equal(await color(), 'rgb(255, 255, 255)');
            await button.hover();
            assert.equal(await color(), 'rgb(255, 255, 255)');
        }
        await click('.swal2-cancel');
        await p.waitForSelector('.swal2-popup', {state:'hidden'});
        assert.equal(await p.locator('.mail-message-select:checked').count(), 2);
        await click('[data-do=deselect]');
        assert(await p.isVisible('#v-search'));
        await click('.pool .star.on');
        await p.waitForSelector('.has-file .star:not(.on)');
        assert.equal(posts.at(-1).get('action'),'messageFlag');
        assert.equal(posts.at(-1).get('value'),'0');
        await click('[data-do=filter]');
        const fields = {matchFrom:'Laura',matchTo:'ventas@',matchCc:'logística',matchBcc:'archivo',
            matchSubject:'Entrega & envío',matchBody:'solicitud #02'};
        for (const [key,value] of Object.entries(fields)) await p.fill('#v-filter [name='+key+']',value);
        await click('[data-days="6"]');
        await click('#v-filter [name=star]');
        await click('[data-do=apply]');
        await p.waitForURL(/star=1/);
        assert(!gets.at(-1).has("action"));
        assert(new URL(p.url()).searchParams.get('since'));
        await click('[data-do=filter]');
        for (const [key,value] of Object.entries(fields)) {
            assert.equal(new URL(p.url()).searchParams.get(key),value);
            assert.equal(await p.inputValue('#v-filter [name='+key+']'),value);
            assert.equal(new URL(await p.locator('.v-open').first().getAttribute('href')).searchParams.get(key),value);
        }
        await click('#v-filter [data-do=clear]');
        await p.waitForURL(url => !url.searchParams.has('matchFrom'));
        assert(!gets.at(-1).has('action'));
        for (const [screen,kind] of Object.entries({contacts:'contacts',folders:'folders',filters:'rules',
                users:'users','filters-spam-first':'spam','filters-activity-first':'activity'})) {
            await open(screen);
            const table = p.locator('[data-pool-id="mail.'+kind+'"]');
            assert(await table.locator('tbody tr').first().isVisible(), screen);
            assert(!await p.isVisible('.v-sources'));
            assert.equal(await p.inputValue('.mail-filter-search [name=listSize]'),'10');
            await click('[data-do=poolColumns]');
            await click('#pool-columns input');
            assert(!await table.locator('th').nth(1).isVisible());
            await click('#pool-columns input');
            assert(await table.locator('th').nth(1).isVisible());
            await p.keyboard.press('Escape');
            if (kind === 'spam') {
                await click('.records .mail-global-spam-delete');
                await click('.swal2-cancel');
            }
            if (kind === 'contacts' || kind === 'folders') {
                await click('.records .danger');
                await click('.swal2-cancel');
                await p.locator('.records tbody td').first().dblclick();
                assert.equal(await p.inputValue('#v-record [name=name]'),kind === 'contacts' ? 'Contacto Uno' : 'Archivo');
                assert.equal(await p.inputValue('#v-record [name=csrf]'),'csrf-token');
                await click('#v-record .v-cancel');
                await click('[data-do=createRecord]');
                assert.equal(await p.inputValue('#v-record [name=name]'),'');
                await p.keyboard.press('Escape');
            }
        }
        await open('inbox');
        await p.waitForSelector('#mail-reader-panel[data-uid="1"]');
        let confirmRead;
        delaySeen = new Promise(resolve => {confirmRead = resolve;});
        const confirmed = p.waitForResponse(r => r.request().postData()?.includes('flag=seen'));
        await p.dblclick('tr[data-id="1"] .v-open');
        assert(await p.isVisible('#app.full #mail-reader-panel[data-uid="1"]'));
        await click('[data-do=back]');
        confirmRead();
        await confirmed;
        await p.waitForSelector('tr[data-id="1"][aria-busy]',{state:'detached'});
        assert(await p.isVisible('.pool'));
        await open('contacts-personal');
        assert.equal(await p.locator('[name=owner],[name=group],[data-field=owner],[data-field=group]').count(),0);
        assert.equal(await p.locator('.records th').count(),3);
        await click('.records .vi-mail');
        await p.waitForURL(/action=compose/);
        assert.equal(gets.at(-1).get('recipient'),'uno@example.com');
        await open('contacts');
        await p.fill('#v-find','Contacto Uno');
        await click('.records [data-sort=email]');
        await p.waitForURL(/listSort=email/);
        assert.equal(gets.at(-1).get('listQuery'),'Contacto Uno');
        assert.equal(gets.at(-1).get('listDir'),'asc');
        assert.equal(gets.at(-1).get('section'),'contacts');
        await open('contacts');
        await click('.records .vi-edit');
        await p.fill('#v-record [name=name]','Cambio de prueba');
        await click('#v-record [value=contactSave]');
        await p.waitForFunction(() => !document.querySelector('#app'));
        assert.equal(posts.at(-1).get('action'),'contactSave');
        assert.equal(posts.at(-1).get('id'),'contacto');
        assert.equal(posts.at(-1).get('name'),'Cambio de prueba');
        for (const screen of ['filters','users']) {
            await open(screen);
            await click('.records tbody .icon');
            assert(await p.isVisible('#v-record form input[name=name]'));
            assert.equal(await p.locator('#v-record .btn-primary').evaluate(b => getComputedStyle(b).backgroundColor),
                'rgb(8, 95, 155)');
            await click('#v-record .v-cancel');
            await click('[data-do=createRecord]');
            assert(await p.isVisible('#v-record form'));
            await p.keyboard.press('Escape');
        }
        await open('preview');
        const frame = p.frameLocator('.mail-html-body');
        for (const id of ['remote','embedded']) {
            const img = frame.locator('#'+id);
            assert(await img.evaluate(async el => {await el.decode(); return el.naturalWidth === 32;}));
        }
        assert(images.some(u => u.searchParams.get('source') === 'https://images.example/banner.png'));
        assert(images.every(u => u.searchParams.has('signature') && u.searchParams.has('expires')));
        assert.equal(await frame.locator('script,form').count(),0);
        assert(await p.isVisible('.reader [data-do=seen]'));
        await click('[data-mode=c]');
        await click('[data-do=expand]');
        await p.waitForSelector('.top .gator-scanner-toolbar');
        assert(await p.locator('.mail-html-body').evaluate(el => el.clientWidth >= innerWidth * 0.9));
        const column = frame.locator('.columns td').first();
        assert.equal(await column.evaluate(el => getComputedStyle(el).display),'table-cell');
        await p.setViewportSize({width:390,height:768});
        assert.equal(await column.evaluate(el => getComputedStyle(el).display),'block');
        assert(await p.locator('.reader').evaluate(el => el.scrollWidth <= el.clientWidth));
        await p.setViewportSize({width:1366,height:768});
        await click('[data-do=back]');
        await open('options');
        await p.selectOption('.mail-theme-choice','green');
        assert.equal(await p.getAttribute('html','data-mail-theme'),'green');
        await open('compose');
        assert(await p.isVisible('.mail-compose-form'));
        await open('challenge');
        assert(!await p.isVisible('.v-side'));
        await p.setViewportSize({width:390,height:768});
        await open('contacts');
        assert(await p.isVisible('.records .vi-edit'));
        assert(await p.evaluate(()=>document.documentElement.scrollWidth <= innerWidth));
        await click('.records .vi-edit');
        assert(await p.isVisible('#v-record [name=email]'));
        await p.keyboard.press('Escape');
        await open('message');
        assert.equal(await p.locator('.modes .v-icon:visible').count(),3);
        assert((await p.locator('tr[data-id]').first().boundingBox()).width >= 375);
        await click('[data-do=filter]');
        assert.equal(await p.locator('#v-filter .dateChoices span:visible').count(),3);
        assert(await p.isVisible('#v-filter [data-do=clear] span'));
        assert(await p.locator('#v-filter').evaluate(d => d.scrollWidth <= d.clientWidth + 1));
        await p.keyboard.press('Escape');
        await click('[data-do=folders]');
        assert(await p.isVisible('.v-side'));
        assert.deepEqual(errors,[]);
        console.log(engine.name(), 'Gator Mail v04 OK');
    } finally {
        await browser.close();
    }
}
(async () => { for (const engine of [chromium,firefox]) await check(engine); })();
