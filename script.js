document.getElementById('goBtn').addEventListener('click', uploadFile);

function uploadFile() {
  const input = document.getElementById('fileInput');
  const file = input.files[0];
  const status = document.getElementById('status');
  const links = document.getElementById('links');
  links.innerHTML = '';
  if (!file) { status.textContent = 'Please choose a PGM (P5) file.'; return; }

  status.textContent = 'Uploading & processing...';

  const fd = new FormData();
  fd.append('file', file, file.name);

  fetch('http://localhost:8000/compress', {    // <-- FIXED
    method: 'POST',
    body: fd
  })
    .then(async res => {
      if (!res.ok) {
        const txt = await res.text();
        throw new Error(txt || 'Server error');
      }
      return res.json();
    })
    .then(json => {
      status.textContent = `Original: ${json.original} bytes — Compressed: ${json.compressed} bytes — Ratio: ${json.ratio.toFixed(6)}`;
      links.innerHTML =
        `<a class="download-btn" href="http://localhost:8000${json.downloadCompressed}">Download compressed (.huff)</a>
         <a class="download-btn" href="http://localhost:8000${json.downloadDecompressed}">Download decompressed (.pgm)</a>`;
    })
    .catch(err => {
      console.error(err);
      status.textContent = 'Error: ' + err.message;
    });
}
