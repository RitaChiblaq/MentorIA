package myfirstmodule.impl;

import java.io.InputStream;
import java.util.List;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import com.mendix.core.Core;
import com.mendix.logging.ILogNode;
import com.mendix.systemwideinterfaces.core.IContext;
import com.mendix.systemwideinterfaces.core.IMendixObject;

/**
 * Shared helpers for MENTOR IA's AI features: reading course PDFs, masking personal data
 * and calling the configured GenAI model with retries and lighter fallback models.
 */
public final class AIHelper {

	private static final ILogNode LOG = Core.getLogger("MentorAI");
	private static final String[] FALLBACK_MODELS = { "gemini-flash-lite-latest", "gemini-flash-latest" };

	private AIHelper() {
	}

	/** Marker put before every page so the AI can tell the student where something is in the script. */
	public static final String PAGE_MARKER = "[Page ";

	/**
	 * Extracts the plain text of a PDF file document with a "[Page n]" marker before every page;
	 * returns null if the file cannot be read.
	 */
	public static String extractPdfText(IContext ctx, IMendixObject fileDocument) {
		try (InputStream in = Core.getFileDocumentContent(ctx, fileDocument)) {
			byte[] bytes = in.readAllBytes();
			try (PDDocument pdf = Loader.loadPDF(bytes)) {
				PDFTextStripper stripper = new PDFTextStripper();
				StringBuilder all = new StringBuilder();
				int pages = pdf.getNumberOfPages();
				for (int i = 1; i <= pages; i++) {
					stripper.setStartPage(i);
					stripper.setEndPage(i);
					String page = stripper.getText(pdf);
					if (page == null || page.isBlank()) continue;
					all.append("\n").append(PAGE_MARKER).append(i).append("]\n").append(page);
				}
				return all.toString().replaceAll("[ \\t]+", " ").replaceAll("\\n{3,}", "\n\n").trim();
			}
		} catch (Exception e) {
			LOG.warn("Could not read PDF", e);
			return null;
		}
	}

	/** Removes names, e-mails, phone numbers and IDs with the app's masking microflow. */
	public static String mask(IContext ctx, String text) {
		if (text == null || text.isBlank()) {
			return text;
		}
		myfirstmodule.proxies.StudentProfile profile =
			myfirstmodule.proxies.microflows.Microflows.sUB_StudentProfile_GetOrCreateForCurrentUser(ctx);
		String masked = myfirstmodule.proxies.microflows.Microflows.sUB_AI_ScrubText(ctx, text, profile);
		if (masked == null || masked.isBlank()) {
			masked = text;
		}
		return maskPeople(masked);
	}

	// Academic titles / salutations followed by one or two capitalised names, e.g. "Prof. Dr. Anna Schmidt", "Frau Meier".
	private static final java.util.regex.Pattern PEOPLE = java.util.regex.Pattern.compile(
		"\\b(?:(?:Prof\\.|Professor(?:in)?|Dr\\.|Dipl\\.-?[A-Za-z]*\\.?|M\\.\\s?Sc\\.|B\\.\\s?Sc\\.|M\\.\\s?A\\.|Herr|Frau|Mr\\.|Mrs\\.|Ms\\.)\\s*)+"
		+ "(?:-?Ing\\.\\s*|rer\\.\\s*\\w+\\.\\s*)*[A-ZÄÖÜ][\\p{L}'-]+(?:\\s+[A-ZÄÖÜ][\\p{L}'-]+)?");
	// Typical labels on title slides, e.g. "Dozent: ...", "Lecturer: ..." -> rest of the line removed.
	private static final java.util.regex.Pattern LABELS = java.util.regex.Pattern.compile(
		"(?im)^(\\s*(?:Dozent(?:in)?|Lehrende[rn]?|Lehrkraft|Lecturer|Instructor|Professor(?:in)?|Autor(?:in)?|Author|Kontakt|Contact|Sprechstunde|Office hours|Raum|Room)\\s*:).*$");

	/** Removes names of lecturers and other people (titles, salutations, labels on title slides). */
	public static String maskPeople(String text) {
		if (text == null) return null;
		String t = PEOPLE.matcher(text).replaceAll("[Person]");
		return LABELS.matcher(t).replaceAll("$1 [removed]");
	}

	/** Short instructions that adapt the AI output to the student's onboarding answers. */
	public static String profileHints(myfirstmodule.proxies.StudentProfile p) {
		if (p == null) return "";
		StringBuilder h = new StringBuilder();
		myfirstmodule.proxies.MainGoal goal = p.getMainGoal();
		if (goal == myfirstmodule.proxies.MainGoal.PruefungBestehen) h.append("- The student's goal is to pass the exam: focus on what is most likely to be asked.\n");
		if (goal == myfirstmodule.proxies.MainGoal.StoffVerstehen) h.append("- The student wants to really understand the topic: explain why things work, not only facts.\n");
		if (goal == myfirstmodule.proxies.MainGoal.BesserOrganisieren) h.append("- The student wants more structure: keep things clearly ordered and short.\n");
		if (Boolean.TRUE.equals(p.getChallengeUnderstanding())) h.append("- The student finds content hard to understand: use very simple words and explain step by step.\n");
		if (Boolean.TRUE.equals(p.getChallengeMotivation())) h.append("- The student struggles with motivation: be encouraging and keep it short.\n");
		if (Boolean.TRUE.equals(p.getMethodExamples())) h.append("- The student learns best with examples: add concrete everyday examples.\n");
		if (Boolean.TRUE.equals(p.getMethodPracticeQuestions())) h.append("- The student likes practice questions: make quiz questions exam-like.\n");
		if (Boolean.TRUE.equals(p.getMethodSummaries())) h.append("- The student likes summaries: make the summary especially clear.\n");
		if (Boolean.TRUE.equals(p.getMethodExplaining())) h.append("- The student learns by explaining: phrase flashcards so they can explain the answer in their own words.\n");
		if (p.getSessionLength() == myfirstmodule.proxies.SessionLength.Min25) h.append("- The student prefers short sessions: keep texts compact.\n");
		return h.length() == 0 ? "" : "Adapt to this student:\n" + h;
	}

	/** Writes a masked entry to the AI audit log. */
	public static void log(IContext ctx, String purpose, String maskedText) {
		try {
			myfirstmodule.proxies.StudentProfile profile =
				myfirstmodule.proxies.microflows.Microflows.sUB_StudentProfile_GetOrCreateForCurrentUser(ctx);
			IMendixObject log = Core.instantiate(ctx, "MyFirstModule.AIRequestLog");
			log.setValue(ctx, "Purpose", purpose);
			log.setValue(ctx, "MaskedText", maskedText == null ? "" : maskedText.substring(0, Math.min(3000, maskedText.length())));
			log.setValue(ctx, "CreatedOn", new java.util.Date());
			if (profile != null) {
				log.setValue(ctx, "MyFirstModule.AIRequestLog_StudentProfile", profile.getMendixObject().getId());
			}
			Core.commit(ctx, log);
		} catch (Exception e) {
			LOG.warn("Could not write AI log", e);
		}
	}

	/**
	 * Sends the prompt to the active text model. Retries when Google is busy and then tries
	 * lighter Gemini models. Returns null when no model answered.
	 */
	public static String ask(IContext ctx, String prompt) throws Exception {
		List<IMendixObject> models = Core.createXPathQuery(
			"//GenAICommons.DeployedModel[IsActive = true()][OutputModality = 'Text']").execute(ctx);
		if (models.isEmpty()) {
			return null;
		}
		// Fast order: configured model -> lighter model right away (usually free of load and quicker)
		// -> short pause and configured model again -> other fallback. Worst case ~4 calls + 6 s waiting.
		genaicommons.proxies.DeployedModel first = genaicommons.proxies.DeployedModel.initialize(ctx, models.get(0));
		String original = first.getModel();
		String[] plan = { FALLBACK_MODELS[0], original, FALLBACK_MODELS[1], FALLBACK_MODELS[0] }; // fast Flash-Lite first
		long[] waitBefore = { 0L, 0L, 0L, 3000L };
		try {
			for (int i = 0; i < plan.length; i++) {
				if (i > 0 && plan[i].equalsIgnoreCase(plan[i - 1])) {
					continue;
				}
				if (waitBefore[i] > 0 && !pause(waitBefore[i])) {
					return null;
				}
				first.setModel(plan[i]);
				long t = System.currentTimeMillis();
				String answer = askOnce(ctx, first, prompt);
				if (answer != null) {
					LOG.info("AI answered with '" + plan[i] + "' in " + (System.currentTimeMillis() - t) + " ms");
					return answer;
				}
			}
		} finally {
			first.setModel(original);
		}
		// Any other active models configured by an admin
		for (int i = 1; i < models.size(); i++) {
			String answer = askOnce(ctx, genaicommons.proxies.DeployedModel.initialize(ctx, models.get(i)), prompt);
			if (answer != null) {
				return answer;
			}
		}
		return null;
	}

	private static String askOnce(IContext ctx, genaicommons.proxies.DeployedModel model, String prompt) {
		try {
			genaicommons.proxies.Response response =
				genaicommons.proxies.microflows.Microflows.chatCompletions_WithoutHistory(ctx, model, prompt, null, null);
			String answer = response == null ? null
				: genaicommons.proxies.microflows.Microflows.response_GetModelResponseString(ctx, response);
			if (answer != null && !answer.isBlank()) {
				return answer;
			}
		} catch (Exception e) {
			LOG.warn("AI call with model '" + model.getModel() + "' failed: " + e.getMessage());
		}
		return null;
	}

	private static boolean pause(long ms) {
		try {
			Thread.sleep(ms);
			return true;
		} catch (InterruptedException ie) {
			Thread.currentThread().interrupt();
			return false;
		}
	}
}
