"""Partes do madmom (BSD-3, CPJKU) que o allin1 usa, reescritas em numpy porque o madmom só existe como código-fonte
para compilar (Cython) e a compilação não foi permitida aqui. Tradução direta do madmom (commit 27f032e):

- espectrograma: FramedSignal (2048, 100 fps, origin 0, end 'normal') -> STFT (np.hanning, janela / 32767 para
  int16, 1024 bins) -> LogarithmicFilterbank (12 por oitava, 30-17000 Hz, norm, unique) -> log10(1 + x);
- DBNDownBeatTrackingProcessor (BarStateSpace, BarTransitionModel, RNNDownBeatTrackingObservationModel, Viterbi).
"""
import numpy as np
import soundfile as sf
from scipy import sparse

# ---------------------------------------------------------------- espectrograma

FRAME_SIZE = 2048
FPS = 100


def load_mono_int16(path: str) -> np.ndarray:
    """Signal(path, num_channels=1): lê o WAV int16 e faz a média dos canais voltando a int16 (trunca)."""
    data, sr = sf.read(path, dtype="int16", always_2d=True)
    assert sr == 44100
    return np.mean(data, axis=-1).astype(np.int16) if data.shape[1] > 1 else data[:, 0]


def _log_frequencies(bands_per_octave, fmin, fmax, fref=440.0):
    left = np.floor(np.log2(float(fmin) / fref) * bands_per_octave)
    right = np.ceil(np.log2(float(fmax) / fref) * bands_per_octave)
    frequencies = fref * 2.0 ** (np.arange(left, right) / float(bands_per_octave))
    frequencies = frequencies[np.searchsorted(frequencies, fmin):]
    return frequencies[:np.searchsorted(frequencies, fmax, "right")]


def _frequencies2bins(frequencies, bin_frequencies, unique_bins=True):
    indices = bin_frequencies.searchsorted(frequencies)
    indices = np.clip(indices, 1, len(bin_frequencies) - 1)
    left = bin_frequencies[indices - 1]
    right = bin_frequencies[indices]
    indices -= frequencies - left < right - frequencies
    return np.unique(indices) if unique_bins else indices


def log_filterbank(sample_rate=44100, num_bins=FRAME_SIZE // 2, bands=12, fmin=30.0, fmax=17000.0) -> np.ndarray:
    bin_frequencies = np.fft.fftfreq(num_bins * 2, 1.0 / sample_rate)[:num_bins]
    bins = _frequencies2bins(_log_frequencies(bands, fmin, fmax), bin_frequencies)
    fb = np.zeros((num_bins, len(bins) - 2), dtype=np.float32)
    for band, index in enumerate(range(len(bins) - 2)):  # TriangularFilter.band_bins(overlap=True)
        start, center, stop = (int(x) for x in bins[index:index + 3])
        if stop - start < 2:
            center, stop = start, start + 1
        c, s = center - start, stop - start
        data = np.zeros(s)
        data[:c] = np.linspace(0, 1, c, endpoint=False)
        data[c:] = np.linspace(1, 0, s - c, endpoint=False)
        data = data.astype(np.float32)
        data /= np.sum(data)  # norm_filters
        lo, hi = start, start + len(data)
        if hi > num_bins:
            data, hi = data[:num_bins - lo], num_bins
        np.maximum(data, fb[lo:hi, band], out=fb[lo:hi, band])
    return fb


_FB = log_filterbank()
_WINDOW = (np.hanning(FRAME_SIZE) / np.iinfo(np.int16).max).astype(np.float32)


def spectrogram(signal: np.ndarray) -> np.ndarray:
    hop = 44100.0 / FPS
    num_frames = int(np.ceil(len(signal) / hop))
    padded = np.concatenate([np.zeros(FRAME_SIZE, signal.dtype), signal, np.zeros(FRAME_SIZE, signal.dtype)])
    out = np.empty((num_frames, _FB.shape[1]), dtype=np.float32)
    for start in range(0, num_frames, 512):
        idx = np.arange(start, min(start + 512, num_frames))
        first = (idx * hop).astype(int) - FRAME_SIZE // 2 + FRAME_SIZE  # ref_sample - frame_size//2, + pad
        frames = padded[first[:, None] + np.arange(FRAME_SIZE)[None, :]].astype(np.float32)
        stft = np.fft.fft(frames * _WINDOW, axis=1)[:, :FRAME_SIZE // 2].astype(np.complex64)
        out[idx] = np.abs(stft) @ _FB
    return np.log10(out + 1).astype(np.float32)


def song_spectrogram(stem_dir) -> np.ndarray:
    """[4 instrumentos (bass, drums, other, vocals), frames, 81], como allin1.spectrogram."""
    return np.stack([spectrogram(load_mono_int16(f"{stem_dir}/{s}.wav")) for s in ("bass", "drums", "other", "vocals")])


# ---------------------------------------------------------------- DBN de batidas e tempos fortes

def _beat_state_space(min_interval, max_interval, num_intervals):
    intervals = np.arange(np.round(min_interval), np.round(max_interval) + 1)
    if num_intervals is not None and num_intervals < len(intervals):
        n = num_intervals
        intervals = []
        while len(intervals) < num_intervals:
            intervals = np.unique(np.round(np.logspace(np.log2(min_interval), np.log2(max_interval), n, base=2)))
            n += 1
    intervals = np.ascontiguousarray(intervals, dtype=int)
    first = np.cumsum(np.r_[0, intervals[:-1]]).astype(int)
    last = np.cumsum(intervals) - 1
    positions = np.concatenate([np.linspace(0, 1, i, endpoint=False) for i in intervals])
    state_intervals = np.concatenate([np.full(i, i) for i in intervals])
    return int(np.sum(intervals)), first, last, positions, state_intervals


class _BarHMM:
    def __init__(self, num_beats, min_interval, max_interval, num_tempi, transition_lambda, observation_lambda):
        n, first, last, pos, ints = _beat_state_space(min_interval, max_interval, num_tempi)
        self.num_states = n * num_beats
        self.positions = np.concatenate([pos + b for b in range(num_beats)])
        state_intervals = np.tile(ints, num_beats)
        firsts = [first + b * n for b in range(num_beats)]
        lasts = [last + b * n for b in range(num_beats)]
        states = np.setdiff1d(np.arange(self.num_states, dtype=np.uint32), np.concatenate(firsts))
        prev = states.astype(np.int64) - 1
        probs = np.ones(len(states))
        for beat in range(num_beats):
            to_states, from_states = firsts[beat], lasts[beat - 1]
            ratio = state_intervals[to_states].astype(float) / state_intervals[from_states].astype(float)[:, None]
            prob = np.exp(-transition_lambda * abs(ratio - 1.0))
            prob[prob <= np.spacing(1)] = 0
            prob /= np.sum(prob, axis=1)[:, None]
            f, t = np.nonzero(prob)
            states = np.hstack((states, to_states[t]))
            prev = np.hstack((prev, from_states[f]))
            probs = np.hstack((probs, prob[prob != 0]))
        # TransitionModel.make_sparse: linha = estado de chegada, coluna = estado anterior.
        self.trans = sparse.csr_matrix((np.log(probs), (states.astype(np.int64), prev)), shape=(self.num_states,) * 2)
        self.pointers = np.zeros(self.num_states, dtype=np.uint32)
        border = 1.0 / observation_lambda
        self.pointers[self.positions % 1 < border] = 1
        self.pointers[self.positions < border] = 2
        self.observation_lambda = observation_lambda

    def viterbi(self, obs):
        dens = np.empty((len(obs), 3))
        with np.errstate(divide="ignore"):
            dens[:, 0] = np.log((1.0 - np.sum(obs, axis=1)) / (self.observation_lambda - 1))
            dens[:, 1] = np.log(obs[:, 0])
            dens[:, 2] = np.log(obs[:, 1])
        # Cada estado tem 1 anterior (o de trás) ou vários (início de batida): resolve as duas partes vetorizadas.
        indptr, idx, logp = self.trans.indptr, self.trans.indices, self.trans.data
        counts = np.diff(indptr)
        single = np.flatnonzero(counts == 1)
        single_prev, single_p = idx[indptr[single]], logp[indptr[single]]
        multi = np.flatnonzero(counts > 1)
        rows = [(s, idx[indptr[s]:indptr[s + 1]], logp[indptr[s]:indptr[s + 1]]) for s in multi]
        width = max(len(r[1]) for r in rows)
        m_prev = np.zeros((len(multi), width), dtype=np.int64)
        m_p = np.full((len(multi), width), -np.inf)
        for r, (_, p, lp) in enumerate(rows):
            m_prev[r, :len(p)], m_p[r, :len(p)] = p, lp
        viterbi = np.log(np.full(self.num_states, 1.0 / self.num_states))
        bt = np.empty((len(obs), self.num_states), dtype=np.uint32)
        for frame in range(len(obs)):
            density = dens[frame, self.pointers]
            cur = np.full(self.num_states, -np.inf)
            cur[single] = viterbi[single_prev] + single_p + density[single]
            bt[frame, single] = single_prev
            cand = viterbi[m_prev] + m_p
            best = np.argmax(cand, axis=1)  # o primeiro maior, como o '>' estrito do madmom
            cur[multi] = cand[np.arange(len(multi)), best] + density[multi]
            bt[frame, multi] = m_prev[np.arange(len(multi)), best]
            viterbi = cur
        state = int(np.argmax(viterbi))
        log_prob = viterbi[state]
        path = np.empty(len(obs), dtype=np.uint32)
        for frame in range(len(obs) - 1, -1, -1):
            path[frame] = state
            state = bt[frame, state]
        return path, log_prob


def dbn_downbeats(activations, threshold, fps=FPS, beats_per_bar=(3, 4), min_bpm=55.0, max_bpm=215.0,
                  num_tempi=60, transition_lambda=100, observation_lambda=16):
    """DBNDownBeatTrackingProcessor.process (correct=True): [[tempo em s, número da batida], ...]."""
    first = 0
    if threshold:
        nz = np.nonzero(activations >= threshold)[0]
        last = 0
        if nz.any():
            first, last = max(0, np.min(nz)), min(len(activations), np.max(nz) + 1)
        activations = activations[first:last]
    if not activations.any():
        return np.empty((0, 2))
    hmms = [_BarHMM(b, 60.0 * fps / max_bpm, 60.0 * fps / min_bpm, num_tempi, transition_lambda, observation_lambda)
            for b in beats_per_bar]
    results = [h.viterbi(activations) for h in hmms]
    best = int(np.argmax([r[1] for r in results]))
    path = results[best][0]
    hmm = hmms[best]
    beat_numbers = hmm.positions[path].astype(int) + 1
    beat_range = hmm.pointers[path] >= 1
    if not beat_range.any():
        return np.empty((0, 2))
    idx = np.nonzero(np.diff(beat_range.astype(int)))[0] + 1
    if beat_range[0]:
        idx = np.r_[0, idx]
    if beat_range[-1]:
        idx = np.r_[idx, beat_range.size]
    beats = np.empty(0, dtype=int)
    if idx.any():
        for left, right in idx.reshape((-1, 2)):
            beats = np.hstack((beats, np.argmax(activations[left:right]) // 2 + left))
    return np.vstack(((beats + first) / float(fps), beat_numbers[beats])).T
