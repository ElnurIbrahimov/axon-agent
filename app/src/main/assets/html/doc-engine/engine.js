/*
 * Axon's offline document engine. DocEngine (Kotlin) loads engine.html in an offscreen WebView with
 * no network, calls axonDocBuild(spec) and receives the finished file through the one bridge
 * method AxonDocBridge.deliver(seq, base64Chunk, last) (seq -1 carries an error). Kotlin, not this
 * page, decides where the file goes and what it is called.
 *
 * spec.kind: "pdf" (render for printing; Kotlin prints), "docx", "pptx", "xlsx", "chart_png".
 */
'use strict';
(function () {
  var LIBS = {
    markdown: '/lib/markdown-preview.js',
    mermaid: '/lib/mermaid.min.js',
    chart: '/lib/chart.umd.js',
    docx: '/engine/docx.iife.js',
    pptx: '/engine/pptxgen.bundle.js',
    xlsx: '/engine/exceljs.min.js'
  };
  var loading = {};

  function need(name) {
    if (!loading[name]) {
      loading[name] = new Promise(function (resolve, reject) {
        var s = document.createElement('script');
        s.src = LIBS[name];
        s.onload = function () { resolve(); };
        s.onerror = function () { reject(new Error('could not load ' + name)); };
        document.head.appendChild(s);
      });
    }
    return loading[name];
  }

  // ---------- bridge ----------

  var CHUNK = 512 * 1024; // base64 characters per call (a multiple of 4)

  function deliverBase64(b64) {
    if (!b64) {
      AxonDocBridge.deliver(0, '', true);
      return;
    }
    var seq = 0;
    for (var i = 0; i < b64.length; i += CHUNK) {
      AxonDocBridge.deliver(seq++, b64.substring(i, i + CHUNK), i + CHUNK >= b64.length);
    }
  }

  function fail(e) {
    var message = (e && e.message) ? e.message : String(e);
    AxonDocBridge.deliver(-1, message.slice(0, 600), true);
  }

  function bytesToBase64(u8) {
    var parts = [];
    var step = 0x6000; // a multiple of 3, so the pieces join into one valid base64 string
    for (var i = 0; i < u8.length; i += step) {
      parts.push(btoa(String.fromCharCode.apply(null, u8.subarray(i, i + step))));
    }
    return parts.join('');
  }

  function base64ToBytes(b64) {
    var bin = atob(b64);
    var out = new Uint8Array(bin.length);
    for (var i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
    return out;
  }

  function escapeHtml(s) {
    return String(s).replace(/[&<>"']/g, function (c) {
      return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c];
    });
  }

  // ---------- shared: images, markdown, charts, diagrams ----------

  var spec = null;

  /** The image Kotlin resolved for a source as the model wrote it, or null (not allowed / not found). */
  function imageFor(src) {
    if (!src || !spec.images) return null;
    return spec.images[src] || null;
  }

  function loadImage(url) {
    return new Promise(function (resolve, reject) {
      var img = new Image();
      img.onload = function () { resolve(img); };
      img.onerror = function () { reject(new Error('an image could not be decoded')); };
      img.src = url;
    });
  }

  /** PNG bytes and size of any image the page can draw (webp, svg ...), for formats that want PNG. */
  function rasterize(url, maxWidth) {
    return loadImage(url).then(function (img) {
      var w = img.naturalWidth || 800;
      var h = img.naturalHeight || 600;
      var scale = maxWidth && w > maxWidth ? maxWidth / w : 1;
      var canvas = document.createElement('canvas');
      canvas.width = Math.max(1, Math.round(w * scale));
      canvas.height = Math.max(1, Math.round(h * scale));
      var ctx = canvas.getContext('2d');
      ctx.fillStyle = '#ffffff';
      ctx.fillRect(0, 0, canvas.width, canvas.height);
      ctx.drawImage(img, 0, 0, canvas.width, canvas.height);
      var dataUrl = canvas.toDataURL('image/png');
      return { b64: dataUrl.split(',')[1], width: canvas.width, height: canvas.height };
    });
  }

  /** An allowed image as {type, bytes, width, height} for docx (png/jpg/gif kept, others to PNG). */
  function imageAsset(src, maxWidth) {
    var img = imageFor(src);
    if (!img) return Promise.resolve(null);
    var dataUrl = 'data:' + img.mime + ';base64,' + img.b64;
    var direct = { 'image/png': 'png', 'image/jpeg': 'jpg', 'image/gif': 'gif' }[img.mime];
    if (direct) {
      return loadImage(dataUrl).then(function (el) {
        return { type: direct, bytes: base64ToBytes(img.b64), b64: img.b64, mime: img.mime, width: el.naturalWidth, height: el.naturalHeight };
      });
    }
    return rasterize(dataUrl, 2000).then(function (r) {
      return { type: 'png', bytes: base64ToBytes(r.b64), b64: r.b64, mime: 'image/png', width: r.width, height: r.height };
    });
  }

  function normalizeMath(s) {
    s = s.replace(/\\\[([\s\S]*?)\\\]/g, function (m, c) { return '\n$$\n' + c.trim() + '\n$$\n'; });
    s = s.replace(/\\\(([\s\S]*?)\\\)/g, function (m, c) { return '$' + c + '$'; });
    return s;
  }

  function makeMarkdown(html) {
    var A = window.AxonMarkdown;
    var md = new A.MarkdownIt({ html: html, linkify: true, typographer: true, breaks: false });
    md.use(A.markdownItKatex, { katex: A.katex, throwOnError: false });
    md.use(A.markdownItTaskLists, { enabled: false });
    return md;
  }

  var PALETTE = ['#2563EB', '#DC2626', '#059669', '#D97706', '#7C3AED', '#0891B2', '#DB2777', '#65A30D', '#9333EA', '#EA580C'];

  function chartConfig(c) {
    var type = c.type || 'line';
    var categories = c.categories || [];
    var series = c.series || [];
    var cfg = {
      data: { labels: categories, datasets: [] },
      options: {
        responsive: false,
        animation: false,
        devicePixelRatio: 1,
        plugins: {
          title: { display: !!c.title, text: c.title || '', font: { size: 30, weight: '600' } },
          legend: { display: type === 'pie' || series.length > 1, labels: { font: { size: 22 } } }
        },
        scales: {}
      }
    };
    if (type === 'pie') {
      cfg.type = 'pie';
      var s0 = series[0] || { values: [] };
      cfg.data.datasets.push({
        label: s0.name || '',
        data: s0.values,
        backgroundColor: s0.values.map(function (_, i) { return PALETTE[i % PALETTE.length]; }),
        borderColor: '#ffffff',
        borderWidth: 2
      });
      return cfg;
    }
    var axisFont = { size: 22 };
    cfg.options.scales = {
      x: { title: { display: !!c.x_label, text: c.x_label || '', font: axisFont }, ticks: { font: axisFont } },
      y: { title: { display: !!c.y_label, text: c.y_label || '', font: axisFont }, ticks: { font: axisFont }, beginAtZero: type !== 'scatter' }
    };
    var numericX = type === 'scatter' || (type === 'line' && !categories.length && series.some(function (s) { return s.x; }));
    if (numericX) cfg.options.scales.x.type = 'linear';
    if (type === 'stacked_bar') {
      cfg.options.scales.x.stacked = true;
      cfg.options.scales.y.stacked = true;
    }
    cfg.type = type === 'stacked_bar' ? 'bar' : type;
    series.forEach(function (s, i) {
      var color = PALETTE[i % PALETTE.length];
      var data = numericX
        ? s.values.map(function (v, p) { return { x: s.x ? s.x[p] : p + 1, y: v }; })
        : s.values;
      cfg.data.datasets.push({
        label: s.name || ('Series ' + (i + 1)),
        data: data,
        borderColor: color,
        backgroundColor: type === 'line' ? color : color + 'CC',
        borderWidth: type === 'line' ? 3 : 1,
        pointRadius: type === 'scatter' ? 5 : (s.values.length > 60 ? 0 : 3),
        showLine: type === 'line',
        tension: 0.2
      });
    });
    return cfg;
  }

  var whiteBackground = {
    id: 'axonWhite',
    beforeDraw: function (chart) {
      var ctx = chart.ctx;
      ctx.save();
      ctx.fillStyle = '#ffffff';
      ctx.fillRect(0, 0, chart.width, chart.height);
      ctx.restore();
    }
  };

  /** A chart spec (render_chart's shape) drawn by Chart.js as a PNG data URL. */
  function chartPng(c, width, height) {
    return need('chart').then(function () {
      return document.fonts.load('16px Inter');
    }).then(function () {
      var canvas = document.createElement('canvas');
      canvas.width = width;
      canvas.height = height;
      canvas.style.width = width + 'px';
      canvas.style.height = height + 'px';
      document.body.appendChild(canvas);
      window.Chart.defaults.font.family = 'Inter, sans-serif';
      window.Chart.defaults.color = '#1f2328';
      var cfg = chartConfig(c);
      cfg.plugins = [whiteBackground];
      var chart = new window.Chart(canvas.getContext('2d'), cfg);
      var url = canvas.toDataURL('image/png');
      chart.destroy();
      canvas.remove();
      return url;
    });
  }

  var mermaidReady = null;

  /** Mermaid source as SVG markup, labels as SVG text (no foreignObject, so it can become a PNG). */
  function mermaidSvg(code, n) {
    if (!mermaidReady) {
      mermaidReady = need('mermaid').then(function () {
        window.mermaid.initialize({
          startOnLoad: false,
          theme: 'neutral',
          securityLevel: 'strict',
          fontFamily: 'Inter, sans-serif',
          htmlLabels: false,
          flowchart: { htmlLabels: false }
        });
      });
    }
    return mermaidReady.then(function () {
      return window.mermaid.render('axon-mermaid-' + n, code);
    }).then(function (r) { return r.svg; });
  }

  // Each chart or mermaid block is a canvas in this renderer; hundreds exhaust it. Counted where a
  // fence is rendered, so every fence form markdown-it accepts (longer, ~~~, in a quote or a list)
  // counts. Kotlin reads the "too_many_diagrams:" prefix as the failure's code.
  var MAX_DIAGRAMS = 40;

  function countDiagram(counter) {
    counter.n++;
    if (counter.n > MAX_DIAGRAMS) {
      throw new Error('too_many_diagrams: at most ' + MAX_DIAGRAMS + ' chart and mermaid blocks in one document');
    }
  }

  function svgDataUrl(svg) {
    return 'data:image/svg+xml;base64,' + btoa(unescape(encodeURIComponent(svg)));
  }

  /** Mermaid's SVG says width 100%: give it its viewBox size times [scale] so it rasterizes sharp. */
  function sizedSvg(svg, scale) {
    var doc = new DOMParser().parseFromString(svg, 'image/svg+xml');
    var el = doc.documentElement;
    var box = (el.getAttribute('viewBox') || '').split(/[\s,]+/).map(Number);
    if (box.length === 4 && box[2] > 0 && box[3] > 0) {
      el.setAttribute('width', String(Math.round(box[2] * scale)));
      el.setAttribute('height', String(Math.round(box[3] * scale)));
      el.removeAttribute('style');
    }
    return new XMLSerializer().serializeToString(el);
  }

  // ---------- PDF: render for printing ----------

  function renderPdf() {
    return need('markdown').then(function () {
      // Raw HTML is never rendered: the Markdown may be the model's or a research report built from
      // web pages. markdown-it then escapes tags and its validateLink drops javascript:/file: links.
      var md = makeMarkdown(false);
      var charts = [];
      var diagramCount = { n: 0 };
      var defaultFence = md.renderer.rules.fence;
      md.renderer.rules.fence = function (tokens, idx, options, env, self) {
        var t = tokens[idx];
        var info = (t.info || '').trim().split(/\s+/)[0];
        if (info === 'mermaid' || info === 'chart') countDiagram(diagramCount);
        if (info === 'mermaid') return '<div class="mermaid">' + escapeHtml(t.content.trim()) + '</div>\n';
        if (info === 'chart') {
          charts.push(t.content);
          return '<figure class="chart" data-chart="' + (charts.length - 1) + '"></figure>\n';
        }
        return defaultFence(tokens, idx, options, env, self);
      };
      var defaultImage = md.renderer.rules.image;
      md.renderer.rules.image = function (tokens, idx, options, env, self) {
        var t = tokens[idx];
        var img = imageFor(t.attrGet('src'));
        if (!img) return '<span class="missing-image">[' + escapeHtml(t.content || 'image') + ']</span>';
        t.attrSet('src', 'data:' + img.mime + ';base64,' + img.b64);
        return defaultImage(tokens, idx, options, env, self);
      };
      document.body.className = 'theme-' + (spec.theme || 'clean');
      document.title = spec.title || 'Document';
      var root = document.getElementById('doc');
      root.innerHTML = md.render(normalizeMath(spec.markdown || ''));
      var work = Promise.resolve();
      var diagrams = root.querySelectorAll('.mermaid');
      Array.prototype.forEach.call(diagrams, function (el, n) {
        work = work.then(function () {
          return mermaidSvg(el.textContent, n).then(function (svg) { el.innerHTML = svg; }, function (e) {
            el.innerHTML = '<pre>' + escapeHtml(el.textContent) + '</pre>';
          });
        });
      });
      var figures = root.querySelectorAll('figure.chart');
      Array.prototype.forEach.call(figures, function (el) {
        work = work.then(function () {
          var c;
          try { c = JSON.parse(charts[Number(el.getAttribute('data-chart'))]); } catch (e) { c = null; }
          if (!c) { el.textContent = '[chart: invalid JSON]'; return; }
          return chartPng(c, 1400, 800).then(function (url) {
            var img = document.createElement('img');
            img.src = url;
            img.alt = c.title || 'chart';
            el.appendChild(img);
          });
        });
      });
      return work.then(function () { return document.fonts.ready; }).then(function () { return ''; });
    });
  }

  // ---------- DOCX ----------

  var DOC_THEMES = {
    clean: { body: 'Calibri', heading: 'Calibri', accent: '1F4E79', size: 22 },
    classic: { body: 'Cambria', heading: 'Calibri', accent: '7A1F1F', size: 23 },
    compact: { body: 'Arial', heading: 'Arial', accent: '333333', size: 19 }
  };

  /** KaTeX MathML -> Word equation parts. Throws on a construct it does not map (the caller falls back). */
  function texToMath(D, tex) {
    var html = window.AxonMarkdown.katex.renderToString(tex, { output: 'mathml', throwOnError: true });
    var dom = new DOMParser().parseFromString(html, 'text/html');
    var math = dom.querySelector('math');
    if (!math) throw new Error('no MathML');
    var semantics = math.querySelector('semantics');
    var root = semantics ? semantics.firstElementChild : math;
    var BIG = { '∑': 'sum', '∏': 'sum', '∫': 'int', '∮': 'int' };

    function kids(el) { return Array.prototype.slice.call(el.children); }
    function bigOp(el) {
      return el && el.localName === 'mo' && BIG[el.textContent.trim()] ? BIG[el.textContent.trim()] : null;
    }
    function seq(list) {
      var out = [];
      for (var i = 0; i < list.length; i++) {
        var el = list[i];
        var name = el.localName;
        var c = kids(el);
        var op = (name === 'munderover' || name === 'msubsup' || name === 'munder' || name === 'msub' || name === 'mover' || name === 'msup') ? bigOp(c[0]) : null;
        if (op) {
          var sub = (name === 'munderover' || name === 'msubsup' || name === 'munder' || name === 'msub') ? conv(c[1]) : undefined;
          var sup = name === 'munderover' || name === 'msubsup' ? conv(c[2]) : (name === 'mover' || name === 'msup' ? conv(c[1]) : undefined);
          var body = i + 1 < list.length ? conv(list[++i]) : [new D.MathRun(' ')];
          var opts = { children: body };
          if (sub) opts.subScript = sub;
          if (sup) opts.superScript = sup;
          out.push(op === 'sum' ? new D.MathSum(opts) : new D.MathIntegral(opts));
          continue;
        }
        out = out.concat(conv(el));
      }
      return out;
    }
    function conv(el) {
      var c = kids(el);
      switch (el.localName) {
        case 'mrow': case 'mstyle': case 'mpadded': case 'semantics': case 'math':
          return seq(c);
        case 'mi': case 'mn': case 'mo': case 'mtext': case 'ms':
          return [new D.MathRun(el.textContent)];
        case 'mspace':
          return [new D.MathRun(' ')];
        case 'annotation': case 'mphantom':
          return [];
        case 'mfrac':
          return [new D.MathFraction({ numerator: conv(c[0]), denominator: conv(c[1]) })];
        case 'msup':
          return [new D.MathSuperScript({ children: conv(c[0]), superScript: conv(c[1]) })];
        case 'msub':
          return [new D.MathSubScript({ children: conv(c[0]), subScript: conv(c[1]) })];
        case 'msubsup':
          return [new D.MathSubSuperScript({ children: conv(c[0]), subScript: conv(c[1]), superScript: conv(c[2]) })];
        case 'munderover':
          return [new D.MathSubSuperScript({ children: conv(c[0]), subScript: conv(c[1]), superScript: conv(c[2]) })];
        case 'munder':
          return [new D.MathSubScript({ children: conv(c[0]), subScript: conv(c[1]) })];
        case 'mover':
          // An accent (hat, bar, arrow) as base then mark: readable, not stacked.
          return conv(c[0]).concat(conv(c[1]));
        case 'msqrt':
          return [new D.MathRadical({ children: seq(c) })];
        case 'mroot':
          return [new D.MathRadical({ children: conv(c[0]), degree: conv(c[1]) })];
        default:
          throw new Error('unsupported MathML ' + el.localName);
      }
    }
    var parts = conv(root);
    if (!parts.length) throw new Error('empty math');
    return new D.Math({ children: parts });
  }

  function mathOrText(D, tex) {
    try {
      return texToMath(D, tex);
    } catch (e) {
      return new D.TextRun({ text: tex, font: 'Cambria Math', italics: true });
    }
  }

  function buildDocx() {
    var work = need('markdown').then(function () { return need('docx'); });
    return work.then(function () {
      var D = window.docx;
      var theme = DOC_THEMES[spec.theme] || DOC_THEMES.clean;
      var md = makeMarkdown(false);
      var tokens = md.parse(normalizeMath(spec.markdown || ''), {});
      var CONTENT_WIDTH = 600; // px at 96 dpi inside A4 margins

      // Images, diagrams and charts are drawn first (async); the walk below is synchronous.
      var assets = {};
      var jobs = [];
      var diagramCount = { n: 0 };
      tokens.forEach(function (t, idx) {
        if (t.type === 'fence') {
          var info = (t.info || '').trim().split(/\s+/)[0];
          if (info === 'mermaid' || info === 'chart') countDiagram(diagramCount);
          if (info === 'mermaid') {
            jobs.push(function () {
              return mermaidSvg(t.content, idx).then(function (svg) {
                return rasterize(svgDataUrl(sizedSvg(svg, 2)), 1600);
              }).then(function (r) {
                // Drawn at 2x; shown at its natural size (half the pixels).
                assets['fence:' + idx] = { type: 'png', bytes: base64ToBytes(r.b64), width: Math.round(r.width / 2), height: Math.round(r.height / 2) };
              }, function () { /* drawn as code below */ });
            });
          } else if (info === 'chart') {
            jobs.push(function () {
              var c;
              try { c = JSON.parse(t.content); } catch (e) { return Promise.resolve(); }
              return chartPng(c, 1400, 800).then(function (url) {
                assets['fence:' + idx] = { type: 'png', bytes: base64ToBytes(url.split(',')[1]), width: 1400, height: 800 };
              });
            });
          }
        }
        (t.children || []).forEach(function (ch) {
          if (ch.type === 'image') {
            var src = ch.attrGet('src');
            jobs.push(function () {
              return imageAsset(src, 2000).then(function (a) { if (a) assets['img:' + src] = a; });
            });
          }
        });
      });
      return jobs.reduce(function (p, job) { return p.then(job); }, Promise.resolve()).then(function () {
        return toDocx(D, theme, tokens, assets, CONTENT_WIDTH);
      });
    }).then(function (doc) {
      return window.docx.Packer.toBase64String(doc);
    });
  }

  function fitted(asset, maxWidth) {
    var w = asset.width || maxWidth;
    var h = asset.height || Math.round(maxWidth * 0.6);
    if (w > maxWidth) { h = Math.round(h * maxWidth / w); w = maxWidth; }
    return { width: w, height: h };
  }

  function toDocx(D, theme, tokens, assets, contentWidth) {
    var children = [];
    var lists = [];
    var orderedCount = 0;
    var quoteDepth = 0;
    var itemFirstParagraph = false;

    function runs(inline, base) {
      var out = [];
      var fmt = { bold: false, italics: false, strike: false };
      var link = null;
      var linkRuns = null;
      (inline.children || []).forEach(function (t) {
        var style = {
          bold: fmt.bold || (base && base.bold) || undefined,
          italics: fmt.italics || (base && base.italics) || undefined,
          strike: fmt.strike || undefined,
          color: base && base.color
        };
        var target = linkRuns || out;
        switch (t.type) {
          case 'text':
            if (t.content) target.push(new D.TextRun(Object.assign({ text: t.content }, style, link ? { style: 'Hyperlink' } : {})));
            break;
          case 'softbreak':
            target.push(new D.TextRun({ text: ' ' }));
            break;
          case 'hardbreak':
            target.push(new D.TextRun({ text: '', break: 1 }));
            break;
          case 'strong_open': fmt.bold = true; break;
          case 'strong_close': fmt.bold = false; break;
          case 'em_open': fmt.italics = true; break;
          case 'em_close': fmt.italics = false; break;
          case 's_open': fmt.strike = true; break;
          case 's_close': fmt.strike = false; break;
          case 'code_inline':
            target.push(new D.TextRun(Object.assign({ text: t.content, font: 'Consolas', shading: { type: D.ShadingType.CLEAR, fill: 'F3F4F6', color: 'auto' } }, style)));
            break;
          case 'math_inline':
            target.push(mathOrText(D, t.content));
            break;
          case 'link_open':
            link = t.attrGet('href');
            linkRuns = [];
            break;
          case 'link_close':
            if (link && /^(https?:|mailto:)/i.test(link)) {
              out.push(new D.ExternalHyperlink({ link: link, children: linkRuns }));
            } else {
              out = out.concat(linkRuns || []);
            }
            link = null;
            linkRuns = null;
            break;
          case 'image':
            var a = assets['img:' + t.attrGet('src')];
            if (a) {
              target.push(new D.ImageRun({ type: a.type, data: a.bytes, transformation: fitted(a, contentWidth), altText: { name: t.content || 'image', description: t.content || '' } }));
            } else {
              target.push(new D.TextRun({ text: '[' + (t.content || 'image') + ']', italics: true, color: '8C959F' }));
            }
            break;
          case 'html_inline':
            if (/^<br\s*\/?>$/i.test(t.content)) target.push(new D.TextRun({ text: '', break: 1 }));
            break;
          default:
            if (t.content) target.push(new D.TextRun(Object.assign({ text: t.content }, style)));
        }
      });
      return out;
    }

    function listOptions() {
      if (!lists.length) return {};
      var top = lists[lists.length - 1];
      var level = Math.min(lists.length - 1, 5);
      if (!itemFirstParagraph) return { indent: { left: 360 * (level + 1) + 260 } };
      itemFirstParagraph = false;
      return top.ordered
        ? { numbering: { reference: 'axon-numbers', level: level, instance: top.instance } }
        : { numbering: { reference: 'axon-bullets', level: level } };
    }

    function quoteOptions() {
      return quoteDepth > 0
        ? { indent: { left: 400 * quoteDepth }, border: { left: { style: D.BorderStyle.SINGLE, size: 12, color: 'C9CED6', space: 8 } } }
        : {};
    }

    var i = 0;
    while (i < tokens.length) {
      var t = tokens[i];
      switch (t.type) {
        case 'heading_open': {
          var level = Number(t.tag.slice(1));
          var headings = [D.HeadingLevel.HEADING_1, D.HeadingLevel.HEADING_2, D.HeadingLevel.HEADING_3, D.HeadingLevel.HEADING_4, D.HeadingLevel.HEADING_5, D.HeadingLevel.HEADING_6];
          children.push(new D.Paragraph({ heading: headings[level - 1], children: runs(tokens[i + 1]) }));
          i += 3;
          continue;
        }
        case 'paragraph_open': {
          var inline = tokens[i + 1];
          var opts = Object.assign({ children: runs(inline, quoteDepth > 0 ? { color: '57606A' } : null) }, listOptions(), quoteOptions());
          children.push(new D.Paragraph(opts));
          i += 3;
          continue;
        }
        case 'bullet_list_open':
          lists.push({ ordered: false });
          break;
        case 'ordered_list_open':
          lists.push({ ordered: true, instance: lists.length && lists[lists.length - 1].ordered ? lists[lists.length - 1].instance : ++orderedCount });
          break;
        case 'bullet_list_close':
        case 'ordered_list_close':
          lists.pop();
          break;
        case 'list_item_open':
          itemFirstParagraph = true;
          break;
        case 'blockquote_open':
          quoteDepth++;
          break;
        case 'blockquote_close':
          quoteDepth--;
          break;
        case 'hr':
          children.push(new D.Paragraph({ children: [], border: { bottom: { style: D.BorderStyle.SINGLE, size: 6, color: 'C9CED6', space: 1 } } }));
          break;
        case 'math_block':
          children.push(new D.Paragraph({ alignment: D.AlignmentType.CENTER, children: [mathOrText(D, t.content.trim())] }));
          break;
        case 'fence':
        case 'code_block': {
          var asset = assets['fence:' + i];
          if (asset) {
            children.push(new D.Paragraph({ alignment: D.AlignmentType.CENTER, children: [new D.ImageRun({ type: 'png', data: asset.bytes, transformation: fitted(asset, contentWidth) })] }));
          } else {
            var lines = t.content.replace(/\n$/, '').split('\n');
            var codeRuns = [];
            lines.forEach(function (line, n) {
              codeRuns.push(new D.TextRun({ text: line, font: 'Consolas', size: 18, break: n > 0 ? 1 : undefined }));
            });
            children.push(new D.Paragraph({ children: codeRuns, shading: { type: D.ShadingType.CLEAR, fill: 'F6F8FA', color: 'auto' }, spacing: { before: 80, after: 160 } }));
          }
          break;
        }
        case 'table_open': {
          var rows = [];
          var row = null;
          var header = false;
          var j = i + 1;
          for (; j < tokens.length && tokens[j].type !== 'table_close'; j++) {
            var tj = tokens[j];
            if (tj.type === 'thead_open') header = true;
            if (tj.type === 'tbody_open') header = false;
            if (tj.type === 'tr_open') row = { header: header, cells: [] };
            if (tj.type === 'tr_close') rows.push(row);
            if (tj.type === 'inline' && row) row.cells.push(tj);
          }
          var columns = rows.reduce(function (m, r) { return Math.max(m, r.cells.length); }, 0) || 1;
          var tableRows = rows.map(function (r) {
            var cells = [];
            for (var c = 0; c < columns; c++) {
              var cellInline = r.cells[c];
              cells.push(new D.TableCell({
                children: [new D.Paragraph({ children: cellInline ? runs(cellInline, r.header ? { bold: true } : null) : [] })],
                shading: r.header ? { type: D.ShadingType.CLEAR, fill: 'EEF1F4', color: 'auto' } : undefined,
                margins: { top: 60, bottom: 60, left: 100, right: 100 }
              }));
            }
            return new D.TableRow({ children: cells, tableHeader: r.header });
          });
          children.push(new D.Table({ rows: tableRows, width: { size: 100, type: D.WidthType.PERCENTAGE } }));
          children.push(new D.Paragraph({ children: [] }));
          i = j + 1;
          continue;
        }
        case 'html_block':
          var text = t.content.replace(/<[^>]*>/g, '').trim();
          if (text) children.push(new D.Paragraph({ children: [new D.TextRun({ text: text })] }));
          break;
        default:
          break;
      }
      i++;
    }

    function listLevels(format, texts) {
      var levels = [];
      for (var l = 0; l < 6; l++) {
        levels.push({
          level: l,
          format: format(l),
          text: texts(l),
          alignment: D.AlignmentType.LEFT,
          style: { paragraph: { indent: { left: 360 * (l + 1) + 260, hanging: 260 } } }
        });
      }
      return levels;
    }

    var headingRun = function (size) { return { run: { font: theme.heading, size: size, bold: true, color: theme.accent }, paragraph: { spacing: { before: 240, after: 120 }, keepNext: true } }; };
    return new D.Document({
      creator: 'Axon',
      title: spec.title || 'Document',
      styles: {
        default: {
          document: { run: { font: theme.body, size: theme.size }, paragraph: { spacing: { after: 120, line: 276 } } },
          heading1: headingRun(36),
          heading2: headingRun(30),
          heading3: headingRun(26),
          heading4: headingRun(24),
          heading5: headingRun(22),
          heading6: headingRun(22),
          hyperlink: { run: { color: '0B57D0', underline: {} } }
        }
      },
      numbering: {
        config: [
          { reference: 'axon-bullets', levels: listLevels(function () { return D.LevelFormat.BULLET; }, function (l) { return ['•', '◦', '▪'][l % 3]; }) },
          { reference: 'axon-numbers', levels: listLevels(function (l) { return [D.LevelFormat.DECIMAL, D.LevelFormat.LOWER_LETTER, D.LevelFormat.LOWER_ROMAN][l % 3]; }, function (l) { return '%' + (l + 1) + '.'; }) }
        ]
      },
      sections: [{
        properties: { page: { size: { width: 11906, height: 16838 }, margin: { top: 1134, bottom: 1134, left: 1077, right: 1077 } } },
        footers: {
          default: new D.Footer({ children: [new D.Paragraph({ alignment: D.AlignmentType.CENTER, children: [new D.TextRun({ children: [D.PageNumber.CURRENT], size: 18, color: '8C959F' })] })] })
        },
        children: children
      }]
    });
  }

  // ---------- PPTX ----------

  var SLIDE_THEMES = {
    light: { bg: 'FFFFFF', title: '111827', text: '374151', accent: '2563EB', font: 'Calibri' },
    dark: { bg: '111827', title: 'F9FAFB', text: 'D1D5DB', accent: '60A5FA', font: 'Calibri' },
    bold: { bg: '0F766E', title: 'FFFFFF', text: 'ECFEFF', accent: 'FDE68A', font: 'Arial' }
  };

  function nativeChart(pptx, slide, c, box, theme) {
    var type = c.type || 'line';
    var series = c.series || [];
    var categories = c.categories || [];
    var types = { line: pptx.ChartType.line, bar: pptx.ChartType.bar, stacked_bar: pptx.ChartType.bar, pie: pptx.ChartType.pie, scatter: pptx.ChartType.scatter };
    var data;
    if (type === 'scatter') {
      data = [{ name: 'X', values: (series[0] && series[0].x) || [] }].concat(series.map(function (s) { return { name: s.name || 'Series', values: s.values }; }));
    } else {
      data = series.map(function (s, i) {
        var labels = categories.length ? categories : s.values.map(function (_, p) { return s.x ? String(s.x[p]) : String(p + 1); });
        return { name: s.name || ('Series ' + (i + 1)), labels: labels, values: s.values };
      });
      if (type === 'pie') data = data.slice(0, 1);
    }
    var opts = Object.assign({}, box, {
      showTitle: !!c.title,
      title: c.title || '',
      titleColor: theme.title,
      titleFontSize: 16,
      showLegend: type === 'pie' || series.length > 1,
      legendPos: 'b',
      legendColor: theme.text,
      catAxisLabelColor: theme.text,
      valAxisLabelColor: theme.text,
      chartColors: PALETTE.map(function (p) { return p.slice(1); }),
      showCatAxisTitle: !!c.x_label,
      catAxisTitle: c.x_label || '',
      showValAxisTitle: !!c.y_label,
      valAxisTitle: c.y_label || '',
      catAxisTitleColor: theme.text,
      valAxisTitleColor: theme.text
    });
    if (type === 'bar' || type === 'stacked_bar') opts.barDir = 'col';
    if (type === 'stacked_bar') opts.barGrouping = 'stacked';
    if (type === 'pie') { opts.showPercent = true; opts.dataLabelColor = 'FFFFFF'; }
    if (type === 'scatter') opts.lineSize = 0;
    slide.addChart(types[type] || pptx.ChartType.line, data, opts);
  }

  function buildPptx() {
    return need('pptx').then(function () {
      var pptx = new window.PptxGenJS();
      pptx.layout = 'LAYOUT_WIDE'; // 13.33 x 7.5 in
      pptx.title = spec.title || 'Slides';
      pptx.author = 'Axon';
      var theme = SLIDE_THEMES[spec.theme] || SLIDE_THEMES.light;
      pptx.defineSlideMaster({
        title: 'AXON',
        background: { color: theme.bg },
        objects: [{ rect: { x: 0, y: 7.32, w: 13.33, h: 0.18, fill: { color: theme.accent } } }],
        slideNumber: { x: 12.45, y: 6.9, w: 0.6, h: 0.3, color: theme.text, fontSize: 10, fontFace: theme.font }
      });
      var slides = spec.slides || [];
      var images = slides.map(function (s) { return s.image ? imageAsset(s.image, 2400) : Promise.resolve(null); });
      return Promise.all(images).then(function (assets) {
        slides.forEach(function (s, n) {
          var slide = pptx.addSlide({ masterName: 'AXON' });
          var layout = s.layout || (n === 0 ? 'title' : 'content');
          var bullets = (s.bullets || []).filter(function (b) { return b != null && String(b).trim() !== ''; });
          if (layout === 'title' || layout === 'section') {
            slide.addText(s.title || '', { x: 0.8, y: layout === 'title' ? 2.4 : 2.9, w: 11.7, h: 1.4, fontSize: layout === 'title' ? 44 : 36, bold: true, color: theme.title, fontFace: theme.font, align: 'left', valign: 'middle', fit: 'shrink' });
            if (bullets.length) {
              slide.addText(bullets.join('\n'), { x: 0.8, y: layout === 'title' ? 3.9 : 4.3, w: 11.7, h: 1.4, fontSize: 22, color: theme.text, fontFace: theme.font, valign: 'top', fit: 'shrink' });
            }
            slide.addShape(pptx.ShapeType.rect, { x: 0.8, y: layout === 'title' ? 2.25 : 2.75, w: 1.2, h: 0.08, fill: { color: theme.accent }, line: { color: theme.accent } });
          } else {
            slide.addText(s.title || '', { x: 0.6, y: 0.35, w: 12.1, h: 1.0, fontSize: 30, bold: true, color: theme.title, fontFace: theme.font, valign: 'middle', fit: 'shrink' });
            var hasSide = !!(assets[n] || s.chart);
            var textBox = { x: 0.6, y: 1.55, w: hasSide && bullets.length ? 6.0 : 12.1, h: 5.4 };
            var sideBox = bullets.length ? { x: 6.9, y: 1.55, w: 5.8, h: 5.4 } : { x: 0.9, y: 1.55, w: 11.5, h: 5.4 };
            if (bullets.length) {
              slide.addText(bullets.map(function (b) {
                var text = String(b);
                var sub = /^(\s{2,}|\t)/.test(text);
                return { text: text.replace(/^\s*[-*•]\s*/, '').trim(), options: { bullet: sub ? { indent: 18 } : true, indentLevel: sub ? 1 : 0, breakLine: true } };
              }), Object.assign({ fontSize: 20, color: theme.text, fontFace: theme.font, valign: 'top', paraSpaceAfter: 10, fit: 'shrink' }, textBox));
            }
            if (assets[n]) {
              var a = assets[n];
              slide.addImage({ data: a.mime + ';base64,' + a.b64, x: sideBox.x, y: sideBox.y, w: sideBox.w, h: sideBox.h, sizing: { type: 'contain', w: sideBox.w, h: sideBox.h } });
            } else if (s.chart) {
              nativeChart(pptx, slide, s.chart, sideBox, theme);
            }
          }
          if (s.notes) slide.addNotes(String(s.notes));
        });
        return pptx.write({ outputType: 'base64' });
      });
    });
  }

  // ---------- XLSX ----------

  var NUMBER_FORMATS = {
    text: '@',
    number: '#,##0.00',
    integer: '#,##0',
    currency: '#,##0.00',
    percent: '0.0%',
    date: 'yyyy-mm-dd',
    datetime: 'yyyy-mm-dd hh:mm'
  };

  function sheetName(raw, used) {
    var name = String(raw || 'Sheet').replace(/[\\\/\?\*\[\]:]/g, ' ').trim().slice(0, 31) || 'Sheet';
    var base = name;
    var n = 2;
    while (used[name.toLowerCase()]) {
      var suffix = ' (' + n++ + ')';
      name = base.slice(0, 31 - suffix.length) + suffix;
    }
    used[name.toLowerCase()] = true;
    return name;
  }

  function cellValue(v, format) {
    if (v === null || v === undefined) return null;
    // A formula is only a {formula} object Kotlin checked; a string starting with "=" stays text.
    if (typeof v === 'object' && typeof v.formula === 'string') return { formula: v.formula };
    if (typeof v === 'object') return null;
    if ((format === 'date' || format === 'datetime') && typeof v === 'string') {
      var d = new Date(/^\d{4}-\d{2}-\d{2}$/.test(v) ? v + 'T00:00:00Z' : v);
      if (!isNaN(d.getTime())) return d;
    }
    return v;
  }

  function buildXlsx() {
    return need('xlsx').then(function () {
      var wb = new window.ExcelJS.Workbook();
      wb.creator = 'Axon';
      wb.created = new Date();
      var used = {};
      (spec.sheets || []).forEach(function (sh) {
        var columns = sh.columns || [];
        var freeze = sh.freeze_header !== false;
        var ws = wb.addWorksheet(sheetName(sh.name, used), { views: freeze ? [{ state: 'frozen', ySplit: 1 }] : [] });
        var rows = sh.rows || [];
        ws.columns = columns.map(function (c, ci) {
          var longest = String(c.header || '').length;
          rows.slice(0, 200).forEach(function (r) {
            var v = r && r[ci];
            if (v !== null && v !== undefined) longest = Math.max(longest, String(v).length);
          });
          var fmt = NUMBER_FORMATS[c.format] || (c.format && String(c.format).length <= 40 ? c.format : undefined);
          return { header: String(c.header || ''), key: 'c' + ci, width: c.width || Math.min(60, Math.max(8, longest + 2)), style: fmt ? { numFmt: fmt } : {} };
        });
        rows.forEach(function (r) {
          var values = {};
          (r || []).forEach(function (v, ci) { values['c' + ci] = cellValue(v, columns[ci] && columns[ci].format); });
          ws.addRow(values);
        });
        var head = ws.getRow(1);
        head.font = { bold: true, color: { argb: 'FFFFFFFF' } };
        head.fill = { type: 'pattern', pattern: 'solid', fgColor: { argb: 'FF1F4E79' } };
        head.alignment = { vertical: 'middle' };
        if (columns.length) ws.autoFilter = { from: { row: 1, column: 1 }, to: { row: 1, column: columns.length } };
      });
      return wb.xlsx.writeBuffer();
    }).then(function (buffer) {
      return bytesToBase64(new Uint8Array(buffer));
    });
  }

  // ---------- MathML for exports ----------

  /** Each {tex, display} as KaTeX MathML (null where KaTeX cannot read it), as UTF-8 JSON. */
  function renderMathMl() {
    return need('markdown').then(function () {
      var katex = window.AxonMarkdown.katex;
      var out = (spec.tex || []).map(function (t) {
        try {
          var html = katex.renderToString(String(t.tex || ''), { output: 'mathml', displayMode: !!t.display, throwOnError: true });
          var m = html.match(/<math[\s\S]*<\/math>/);
          return m ? m[0] : null;
        } catch (e) {
          return null;
        }
      });
      return bytesToBase64(new TextEncoder().encode(JSON.stringify(out)));
    });
  }

  // ---------- entry ----------

  window.axonDocBuild = function (input) {
    spec = input || {};
    var job;
    switch (spec.kind) {
      case 'pdf': job = renderPdf(); break;
      case 'docx': job = buildDocx(); break;
      case 'pptx': job = buildPptx(); break;
      case 'xlsx': job = buildXlsx(); break;
      case 'chart_png': job = chartPng(spec.chart || {}, spec.width || 1600, spec.height || 900).then(function (url) { return url.split(',')[1]; }); break;
      case 'mathml': job = renderMathMl(); break;
      default: job = Promise.reject(new Error('unknown kind ' + spec.kind));
    }
    job.then(deliverBase64, fail);
  };
})();
