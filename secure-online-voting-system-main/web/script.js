// ========== COMMON FUNCTIONS ==========
async function apiRequest(url, method = 'GET', body = null) {
    const options = {
        method: method,
        credentials: 'same-origin',
        headers: { 'Content-Type': 'application/x-www-form-urlencoded' }
    };
    if (body) options.body = new URLSearchParams(body).toString();
    const response = await fetch(url, options);
    const data = await response.json();
    if (!response.ok) throw new Error(data.error || 'Something went wrong');
    return data;
}

function showMessage(message, type) {
    const el = document.getElementById('message');
    if (el) {
        el.textContent = message;
        el.className = 'message ' + type;
    }
}

async function logout() {
    try { await apiRequest('/api/logout', 'POST'); } catch (e) {}
    window.location.href = 'login.html';
}

// ========== AUTH ==========
if (document.getElementById('loginForm')) {
    document.getElementById('loginForm').addEventListener('submit', async function(e) {
        e.preventDefault();
        const fd = new FormData(this);
        try {
            await apiRequest('/api/login', 'POST', { email: fd.get('email'), password: fd.get('password') });
            window.location.href = 'vote.html';
        } catch (error) { showMessage(error.message, 'error'); }
    });
}

if (document.getElementById('registerForm')) {
    document.getElementById('registerForm').addEventListener('submit', async function(e) {
        e.preventDefault();
        const fd = new FormData(this);
        try {
            await apiRequest('/api/register', 'POST', {
                name: fd.get('name'), 
                email: fd.get('email'),
                voterId: fd.get('voterId'), 
                password: fd.get('password')
            });
            showMessage('Registration successful! Redirecting...', 'success');
            setTimeout(() => window.location.href = 'login.html', 1500);
        } catch (error) { showMessage(error.message, 'error'); }
    });
}

if (document.getElementById('adminLoginForm')) {
    document.getElementById('adminLoginForm').addEventListener('submit', async function(e) {
        e.preventDefault();
        const fd = new FormData(this);
        try {
            await apiRequest('/api/admin/login', 'POST', { username: fd.get('username'), password: fd.get('password') });
            window.location.href = 'admin_dashboard.html';
        } catch (error) { showMessage(error.message, 'error'); }
    });
}

// ========== VOTER DASHBOARD ==========
async function fetchVoterElections() {
    try {
        const elections = await apiRequest('/api/elections');
        const container = document.getElementById('electionList');
        container.innerHTML = '';
        elections.forEach(election => {
            if (election.status === 'ACTIVE') {
                const card = document.createElement('div');
                card.className = 'card';
                card.innerHTML = `
                    <h3>${election.title}</h3>
                    <p>${election.description}</p>
                    <button onclick="loadCandidatesForVote(${election.id})">Vote Now</button>
                `;
                container.appendChild(card);
            }
        });
    } catch (error) { showMessage(error.message, 'error'); }
}

let selectedElectionId = null;
async function loadCandidatesForVote(electionId) {
    selectedElectionId = electionId;
    try {
        const candidates = await apiRequest(`/api/candidates?electionId=${electionId}`);
        const container = document.createElement('div');
        container.innerHTML = '<h2>Select Candidate</h2>';
        const grid = document.createElement('div');
        grid.className = 'candidates-grid';
        candidates.forEach(c => {
            const card = document.createElement('div');
            card.className = 'candidate-card';
            card.innerHTML = `
                <div class="candidate-symbol">${c.symbol || '🗳️'}</div>
                <div class="candidate-name">${c.name}</div>
                <div class="candidate-party">${c.party}</div>
            `;
            card.onclick = () => {
                document.querySelectorAll('.candidate-card').forEach(x => x.classList.remove('selected'));
                card.classList.add('selected');
                card.dataset.id = c.id;
            };
            grid.appendChild(card);
        });
        const btn = document.createElement('button');
        btn.textContent = 'Submit Vote';
        btn.onclick = () => castVote(selectedElectionId);
        grid.appendChild(btn);
        container.appendChild(grid);
        document.getElementById('electionList').innerHTML = '';
        document.getElementById('electionList').appendChild(container);
    } catch (error) { showMessage(error.message, 'error'); }
}

async function castVote(electionId) {
    const selected = document.querySelector('.candidate-card.selected');
    if (!selected) { showMessage('Please select a candidate', 'error'); return; }
    try {
        await apiRequest('/api/vote', 'POST', { electionId, candidateId: selected.dataset.id });
        showMessage('Vote cast successfully!', 'success');
        setTimeout(() => window.location.href = 'results.html?electionId=' + electionId, 1500);
    } catch (error) { showMessage(error.message, 'error'); }
}

// ========== RESULTS ==========
let chartInstance = null;
async function loadElectionDropdown() {
    try {
        const elections = await apiRequest('/api/elections');
        const select = document.getElementById('electionSelect');
        select.innerHTML = '';
        elections.forEach(e => {
            const opt = document.createElement('option');
            opt.value = e.id;
            opt.textContent = e.title;
            select.appendChild(opt);
        });
        const urlParams = new URLSearchParams(window.location.search);
        const id = urlParams.get('electionId');
        if (id) select.value = id;
        fetchResults();
    } catch (error) { showMessage(error.message, 'error'); }
}

async function fetchResults() {
    const electionId = document.getElementById('electionSelect')?.value;
    if (!electionId) return;
    try {
        const results = await apiRequest(`/api/results?electionId=${electionId}`);
        const container = document.getElementById('resultsContainer');
        container.innerHTML = '';
        const names = [], votes = [];
        results.forEach(c => {
            names.push(c.name);
            votes.push(c.votes);
            const total = results.reduce((s, x) => s + x.votes, 0);
            const pct = total > 0 ? ((c.votes / total) * 100).toFixed(1) : 0;
            const div = document.createElement('div');
            div.innerHTML = `
                <div style="display:flex;justify-content:space-between;margin:10px 0;">
                    <span>${c.symbol} ${c.name} (${c.party})</span>
                    <span>${c.votes} votes (${pct}%)</span>
                </div>
                <div class="progress-bar"><div class="progress-fill" style="width:${pct}%"></div></div>
            `;
            container.appendChild(div);
        });
        if (document.getElementById('resultsChart')) {
            const ctx = document.getElementById('resultsChart').getContext('2d');
            if (chartInstance) chartInstance.destroy();
            chartInstance = new Chart(ctx, {
                type: 'doughnut',
                data: {
                    labels: names,
                    datasets: [{ data: votes, backgroundColor: ['#1a237e', '#0d47a1', '#1976d2', '#42a5f5', '#64b5f6'] }]
                },
                options: { responsive: true }
            });
        }
    } catch (error) { showMessage(error.message, 'error'); }
}

// ========== ADMIN DASHBOARD ==========
async function loadAdminElections() {
    try {
        const elections = await apiRequest('/api/admin/elections');
        const table = document.getElementById('electionsTable');
        while (table.rows.length > 1) table.deleteRow(1);
        elections.forEach(e => {
            const row = table.insertRow();
            row.innerHTML = `
                <td>${e.id}</td>
                <td>${e.title}</td>
                <td>${e.status}</td>
                <td>${e.candidateCount}</td>
                <td>${e.voteCount}</td>
                <td><button onclick="deleteElection(${e.id})">Delete</button></td>
            `;
        });
        const select = document.getElementById('candidateElectionSelect');
        select.innerHTML = '';
        elections.forEach(e => {
            const opt = document.createElement('option');
            opt.value = e.id;
            opt.textContent = e.title;
            select.appendChild(opt);
        });
        if (elections.length > 0) loadCandidatesForAdmin();
    } catch (error) { showMessage(error.message, 'error'); }
}

function showCreateElectionForm() {
    document.getElementById('electionForm').style.display = 'block';
}

async function createElection() {
    const title = document.getElementById('electionTitle').value;
    const description = document.getElementById('electionDesc').value;
    const status = document.getElementById('electionStatus').value;
    try {
        await apiRequest('/api/admin/elections/create', 'POST', { title, description, status });
        document.getElementById('electionForm').style.display = 'none';
        loadAdminElections();
        showMessage('Election created', 'success');
    } catch (error) { showMessage(error.message, 'error'); }
}

async function deleteElection(id) {
    if (!confirm('Delete this election?')) return;
    try {
        await apiRequest('/api/admin/elections/delete', 'POST', { id });
        loadAdminElections();
    } catch (error) { showMessage(error.message, 'error'); }
}

function showAddCandidateForm() {
    document.getElementById('candidateForm').style.display = 'block';
}

async function addCandidate() {
    const electionId = document.getElementById('candidateElectionSelect').value;
    const name = document.getElementById('candidateName').value;
    const party = document.getElementById('candidateParty').value;
    const symbol = document.getElementById('candidateSymbol').value || '🗳️';
    try {
        await apiRequest('/api/admin/candidates/add', 'POST', { electionId, name, party, symbol });
        document.getElementById('candidateForm').style.display = 'none';
        loadCandidatesForAdmin();
    } catch (error) { showMessage(error.message, 'error'); }
}

async function loadCandidatesForAdmin() {
    const electionId = document.getElementById('candidateElectionSelect').value;
    if (!electionId) return;
    try {
        const candidates = await apiRequest(`/api/candidates?electionId=${electionId}`);
        const table = document.getElementById('candidatesTable');
        while (table.rows.length > 1) table.deleteRow(1);
        candidates.forEach(c => {
            const row = table.insertRow();
            row.innerHTML = `
                <td>${c.id}</td>
                <td>${c.name}</td>
                <td>${c.party}</td>
                <td>${c.symbol}</td>
                <td>${c.votes}</td>
                <td><button onclick="deleteCandidate(${c.id})">Delete</button></td>
            `;
        });
    } catch (error) { showMessage(error.message, 'error'); }
}

async function deleteCandidate(id) {
    if (!confirm('Delete candidate?')) return;
    try {
        await apiRequest('/api/admin/candidates/delete', 'POST', { id });
        loadCandidatesForAdmin();
    } catch (error) { showMessage(error.message, 'error'); }
}

// ========== VOTERS LIST ==========
let allVoters = [];
async function fetchVoters() {
    try {
        allVoters = await apiRequest('/api/admin/voters');
        renderVotersTable(allVoters);
    } catch (error) { showMessage(error.message, 'error'); }
}

function filterVoters() {
    const search = document.getElementById('searchInput').value.toLowerCase();
    const filtered = allVoters.filter(v => 
        v.name.toLowerCase().includes(search) ||
        v.email.toLowerCase().includes(search) ||
        v.voterId.toLowerCase().includes(search)
    );
    renderVotersTable(filtered);
}

function renderVotersTable(voters) {
    const table = document.getElementById('votersTable');
    while (table.rows.length > 1) table.deleteRow(1);
    voters.forEach(v => {
        const row = table.insertRow();
        row.innerHTML = `
            <td>${v.id}</td>
            <td>${v.name}</td>
            <td>${v.email}</td>
            <td>${v.voterId}</td>
            <td>${v.hasVoted ? '✅ Voted' : '⏳ Pending'}</td>
        `;
    });
}

// ==========================================
// ===== NAV TOGGLE (ADDED) =====
// ==========================================
document.addEventListener('DOMContentLoaded', function() {
    const navToggle = document.querySelector('.nav-toggle');
    const navMenu = document.querySelector('.nav-menu');

    if (navToggle && navMenu) {
        navToggle.addEventListener('click', function() {
            navToggle.classList.toggle('active');
            navMenu.classList.toggle('active');
        });

        // Close menu when clicking a link
        navMenu.querySelectorAll('a').forEach(link => {
            link.addEventListener('click', () => {
                navToggle.classList.remove('active');
                navMenu.classList.remove('active');
            });
        });
    }
});