import os, base64, json, urllib.request, subprocess, sys

token = subprocess.check_output(['gh','auth','token'], text=True).strip()
owner = 'aloereian-boop'
repo = 'nova-vpn-project'

def api(method, url, data=None):
    req = urllib.request.Request(url, data=json.dumps(data).encode() if data else None, method=method)
    req.add_header('Authorization', f'token {token}')
    req.add_header('Accept', 'application/vnd.github+json')
    req.add_header('User-Agent', 'nova-vpn-uploader')
    if data is not None:
        req.add_header('Content-Type', 'application/json')
    try:
        with urllib.request.urlopen(req) as r:
            return r.status, json.loads(r.read().decode())
    except urllib.error.HTTPError as e:
        body = e.read().decode()
        return e.code, body

# get main ref
status, ref = api('GET', f'https://api.github.com/repos/{owner}/{repo}/git/ref/heads/main')
if status != 200:
    print('ref get fail', status, ref)
    sys.exit(1)
base_commit = ref['object']['sha']
status, commit = api('GET', f'https://api.github.com/repos/{owner}/{repo}/git/commits/{base_commit}')
base_tree = commit['tree']['sha']
print('base', base_commit, base_tree)

# collect files (skip upload scripts)
files = []
for root, dirs, filenames in os.walk('.'):
    for fn in filenames:
        full = os.path.join(root, fn)
        rel = full.replace('.\\','').replace('\\','/')
        if rel.startswith('_upload') or rel.startswith('_init'):
            continue
        files.append(rel)
files.sort()
print('files:', len(files))

blobs = []
for rel in files:
    with open(rel.replace('/', os.sep), 'rb') as f:
        content = base64.b64encode(f.read()).decode()
    status, resp = api('POST', f'https://api.github.com/repos/{owner}/{repo}/git/blobs', {
        'content': content,
        'encoding': 'base64'
    })
    if status != 201:
        print('blob fail', rel, status, str(resp)[:200])
        sys.exit(1)
    sha = resp['sha']
    blobs.append({'path': rel, 'mode': '100644', 'type': 'blob', 'sha': sha})
    print('blob', rel)

status, resp = api('POST', f'https://api.github.com/repos/{owner}/{repo}/git/trees', {'base_tree': base_tree, 'tree': blobs})
if status != 201:
    print('tree fail', status, resp)
    sys.exit(1)
tree_sha = resp['sha']

status, resp = api('POST', f'https://api.github.com/repos/{owner}/{repo}/git/commits', {
    'message': 'Add Android VPN app and Telegram admin bot',
    'tree': tree_sha,
    'parents': [base_commit]
})
if status != 201:
    print('commit fail', status, resp)
    sys.exit(1)
commit_sha = resp['sha']

status, resp = api('PATCH', f'https://api.github.com/repos/{owner}/{repo}/git/refs/heads/main', {
    'sha': commit_sha,
    'force': False
})
print('update ref', status)
if status != 200:
    print(resp)
    sys.exit(1)
print('DONE https://github.com/%s/%s' % (owner, repo))
