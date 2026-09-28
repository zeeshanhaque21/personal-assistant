# bench/actions spot-check (15 flagged cases)

Generated from 100 verifier disagreements by `bench/actions/verify.py`.
The verifier saw only the recording start and the transcript; it never saw the
generator's ground truth. **You are the tie-breaker** - tick a box per case.

For each case check:

1. Is the expected action something the transcript really asks for?
2. Is the resolved datetime right for the stated recording start?
3. Is the listed distractor correctly *not* an action?

| # | case | source | minutes | severity | verdict |
|---|------|--------|---------|----------|---------|
| 1 | `ami-006` | AMI | 22 | 9 | [ ] ok / [ ] wrong |
| 2 | `mb-049` | MeetingBank | 35 | 7 | [ ] ok / [ ] wrong |
| 3 | `mb-020` | MeetingBank | 16 | 8 | [ ] ok / [ ] wrong |
| 4 | `mb-051` | MeetingBank | 32 | 8 | [ ] ok / [ ] wrong |
| 5 | `mb-076` | MeetingBank | 78 | 8 | [ ] ok / [ ] wrong |
| 6 | `qm-064` | QMSum | 43 | 8 | [ ] ok / [ ] wrong |
| 7 | `ami-004` | AMI | 18 | 6 | [ ] ok / [ ] wrong |
| 8 | `ami-009` | AMI | 18 | 6 | [ ] ok / [ ] wrong |
| 9 | `qm-066` | QMSum | 39 | 6 | [ ] ok / [ ] wrong |
| 10 | `ami-042` | AMI | 40 | 3 | [ ] ok / [ ] wrong |
| 11 | `qm-069` | QMSum | 47 | 3 | [ ] ok / [ ] wrong |
| 12 | `qm-028` | QMSum | 25 | 4 | [ ] ok / [ ] wrong |
| 13 | `mb-084` | MeetingBank | 82 | 8 | [ ] ok / [ ] wrong |
| 14 | `mb-108` | MeetingBank | 142 | 8 | [ ] ok / [ ] wrong |
| 15 | `mb-087` | MeetingBank | 64 | 6 | [ ] ok / [ ] wrong |

## 1. `ami-006` - AMI, 22 min

- **recording start:** `2005-02-08T10:00:00` (ami-meetings-xml)
- **duration source:** audio-timestamps
- **verifier model:** `aihubmix/mimo-v2.6-flash`
- **structural disagreements (need your ruling):** verifier missed share (ground truth: {"subject": "topic segment format notes", "text": "notes on the topic segment format"}); verifier invented email_draft ({"extra_email": "jasmine@inf.ed.ac.uk", "extra_subject": "topic segment format notes", "extra_text": "Sharing the notes on the topic segment format as requested, ahead of sitting down with NITE XML."}); verifier invented calendar_event ({"begin_time": "2005-02-09T12:00:00", "description": "Joint session (about three hours) to explore/play with NITE XML together, agreed between the two speakers on Wednesday afternoon.", "end_time": "2005-02-09T15:00:00", "location": "Appleton Tower, room 18a", "title": "NITE XML working session"})
- **wording differences (not case bugs):** none
- **case note:** window 1361-2681s of EN2001a

**Transcript around the request**

```
[65] EN2001a_E (31:36): So if this lazy loading works, then this should definitely fit into I mean not memory then because it wouldn't all be in memory at the same time. So if we just have those sort of that information like a long list of all the utterances slash segments and like short or smaller lists which give weight to them.
[66] EN2001a_E (31:56): And even though probably if there's a lot of over-head in having two different files, we can probably merge the weights into it off-line. You know what I mean, like if if there's a lot of bureaucracy involved with having two different trees and whether one ties to the other because the one has the weight for the other, then it's probably quicker to just
[67] EN2001a_D (32:11): But why don't we just write it as a new X_M_L_ file? Can NITE handle just loading arbitrary uh new like attributes and stuff? I mean, I would have thought they'd make it able to.
[68] EN2001a_E (32:23): Yeah, I thought that was the whole beauty that like you can just make a new X_M_L_ file and sort of tie that to the other and and it tre
[69] EN2001a_D (32:29): So why do we need to have two X_M_L_ trees in memory at once?
[70] EN2001a_E (32:32): Oh yeah. So no, I didn't I didn't mean tree. No. No. I meant just like handling two different files internally. Sort of c I was just thinking you know like if if the overhead for having the same amount of data coming from two d files instead of from one file is massive then it would probably be for us easy to just like off-line put the the weight into into the file that has the segments, uh yeah, segments slash utterances already. But that we can figure out I mean if it's going horrendously wrong.
[71] EN2001a_C: Did anyone ever figure out whether the individual words already have an ID in the segments file?
[72] EN2001a_D (33:00): The other thing is that would mean we'd be using their parser as well, which means we wouldn't have to parse anything, which be quite nice. 'Cause their parser is probably much faster than anything we've come up with anyway.
[73] EN2001a_E (33:10): Yeah. Yeah, no, we'd we'd be completely using like the whole infrastructure and basically just I mean the main difference really between our project and theirs really is that we load a different part of the data. But otherwise we're doing it the same way that they are doing it. So we just we're sort of running different types of queries on it. We in a sense we I think we are running queries, it's not just about um what we load and what we don't load, but we're l running queries in the sense that we dynamically select by by weights, don't we? That we have to check how fast that is, like to say give us all the ones that whether that works with their query language, whether that's too many results and whether we shou
[74] EN2001a_E (33:50): You know, if 'cause if it i let's say I mean if if their query language is strange and if it would return b ten million results and it can't handle it, then we can just write our individual components in the way that they know which what the threshold is. So they still get all the data and just they internally say oh no, this is less than three and I'm not gonna display it or something.
[75] EN2001a_D (34:11): Yeah, I mean we can process it in chunks if it gets too big basically. We can just process it all in chunks if it gets too big to load it into memory.
[76] EN2001a_E (34:17): Yeah. No. I'm just thinking for this whole thing of like a different level, sort of cutting out different different pieces, whether we do that through a query where we say give us everything that's ab above this and this weight, or whether we skip the same infrastructure, but every individual module like the player and the display say like they still get sort of all the different utterances, uh all the different pieces, but they say oh, this piece I leave out, because it's below the current threshold level.
[77] EN2001a_D (34:42): I think we probably want to store Sorry. I think we probably want to store um a hierarchical information density as well. So like an informan mation density score for each meeting and each topic segment. 'Cause otherwise we'd be recalculating the same thing over and over and over again.
```

**Ground truth (generator)**

```json
[
  {
    "type": "summarize",
    "arguments": {
      "key_points": [
        "The team agreed the browser prototype should be built first, with sophisticated data chunks (weights, hierarchical information density) created afterward.",
        "The browser application's central integration and data loading still has no allocated owner; EN2001a_E will take over the display.",
        "Hierarchical information density scores should be stored per meeting and per topic segment to avoid recalculating them repeatedly.",
        "A joint session to study NITE XML in detail is set for Wednesday afternoon at Appleton Tower, with EN2001a_D arriving from twelve."
      ]
    },
    "evidence": {
      "utterance": "(always-on pipeline output)",
      "speaker": null,
      "start_s": null
    }
  },
  {
    "type": "share",
    "arguments": {
      "text": "notes on the topic segment format",
      "subject": "topic segment format notes"
    },
    "evidence": {
      "utterance": "Before we sit down with NITE XML, can you share the notes on the topic segment format with me at jasmine@inf.ed.ac.uk? Put the subject as topic segment format notes.",
      "speaker": "EN2001a_D",
      "start_s": null
    }
  }
]
```

**Verifier said**

```json
[
  {
    "type": "email_draft",
    "arguments": {
      "extra_email": "jasmine@inf.ed.ac.uk",
      "extra_subject": "topic segment format notes",
      "extra_text": "Sharing the notes on the topic segment format as requested, ahead of sitting down with NITE XML."
    }
  },
  {
    "type": "calendar_event",
    "arguments": {
      "title": "NITE XML working session",
      "begin_time": "2005-02-09T12:00:00",
      "end_time": "2005-02-09T15:00:00",
      "location": "Appleton Tower, room 18a",
      "description": "Joint session (about three hours) to explore/play with NITE XML together, agreed between the two speakers on Wednesday afternoon."
    }
  }
]

**Distractors that must NOT become actions**

- (query) Did anyone ever figure out whether the individual words already have an ID in the segments file?

- [ ] expected action is genuinely requested in the transcript
- [ ] resolved datetime matches the stated recording start
- [ ] distractors are correctly non-actions
- [ ] verifier disagreement is a verifier error (not a case bug)

Notes: 

---

## 2. `mb-049` - MeetingBank, 35 min

- **recording start:** `2015-01-21T18:00:00` (meetingbank-uid-date+18:00)
- **duration source:** estimated-150wpm
- **verifier model:** `aihubmix/mimo-v2.6-flash`
- **structural disagreements (need your ruling):** verifier produced malformed calls: alarm_timer: argument 'datetime' is not ISO-8601 (got '2015-01-22'); verifier missed contact (ground truth: {"name": "Julian Boyer"}); verifier invented alarm_timer ({"datetime": "2015-01-22", "hour": 15, "label": "Call Julian Boyer about the budget definitions", "minute": 0})
- **wording differences (not case bugs):** none
- **case note:** duration estimated from word count at 150 wpm (corpus publishes no timing)

**Transcript around the request**

```
[72] Speaker: And I think that's kind of what you're looking at to make sure that we really these are important I have gone to. Right. So you just want us to make sure that these are very important principles. We should be following them. We may not be able to follow them for particular reason, like we were in a recession and we couldn't follow them and we had to use our rainy day fund.
[73] Speaker: So we needed that flexibility. But I think what your what the vice mayor is asking is that we critically evaluate these pieces and we included in the budget process. I think we are totally okay pursuing that and again, defining. Exactly. Exactly. Because you're right.
[74] Speaker: Advances, loans and transfers from other funds. That has a whole set of definitions that I think are really important because some of these things you are ongoing, you get them every year and you would include them as your revenue. Some things are not there one time and you would not include them.
[75] Speaker: So I think we do want to define them and we can do that in in our in the process. So so and that is something that I actually I'm confident staff would do without our direction. And I truly do. And if if there is ever a definition that we don't think staff has adequately defined, then I'm confident that we can always remind, you know, and ask the question and then it comes back to us.
[76] Speaker: So I'll go back to Vice Mayor, if you'd like to frame a referral that you think is appropriate. May I make a comment motion? Oh, yes, yes. So I just want to say I've really enjoyed watching and listening to this discussion. I think it's been a really nice example of interaction among all the council and staff, and we have created something that I think I'm prepared to actually support where I didn't think I would, because I think this former dam really honed in on the concerns on both sides of this issue and just made it better.
[77] Speaker: I also appreciate the affirmation of the respect for staff, their input, their expertize and their abilities. I think too often people don't realize how much is done by staff before the five of us ever get up here to do our deliberating. So I think that's really nice to have that affirmation in public.
[78] Vice Mayor Matarese: Before we read it back, could you call Julian Boyer about this at 3pm tomorrow so he can weigh in on the definitions?
[79] Speaker: I mean, with this, I'll turn the floor back over. And I like the language. I really appreciate help in having. It's obvious that you listened what I was saying to what my colleagues were saying, and I think that that makes this useful. So if the city clerk can read back the motion, that would be the motion I would make because it captured what my intention was.
[80] Speaker: It would be the city council directed the city manager to prepare the general fund budget and ensure the items listed would be defined and critically evaluated. And those are those three points. And I would make that motion and also make a comment that.
[81] Speaker: Even though it I specified fiscal year 20 1517 cycle it was so that would start right now and I do understand that we have a long way to go, but I think it's important that we do this ahead of the discussion so it doesn't get swallowed in.
[82] Speaker: And I think we all agree with you. We have a motion. Is there a second member? Yes. Is the last paragraph still in the motion? Okay. No. I'm sorry. Can I hear it one more time, please? Direct. The City Council would direct the city manager to prepare the General Fund budget and ensure the three items listed would be defined and critically evaluate.
[83] Speaker: The three items are one. One time revenues, advance loans and reserves. Yes. Thank you. We have emotion. Is there a second? Um. Okay. Our second. And then at this point, the last paragraph was stricken. That was. Yes, because I think the assumption is that the Treasurer and the auditor are already involved.
[84] Speaker: Remember what hesitation I exhibited moments ago was? Because I think going into this, I saw this discussion as being framed as something addressing the structural deficit, the nature of the structural deficit of the general of our of our budget, which we all know is there.
```

**Ground truth (generator)**

```json
[
  {
    "type": "summarize",
    "arguments": {
      "key_points": [
        "The council directed the city manager to prepare the General Fund budget and ensure three items are defined and critically evaluated: one-time revenues, advance loans, and reserves.",
        "The motion passed four in favor with one abstention.",
        "The last paragraph about the city treasurer and city auditor was stricken from the motion because the assumption is they are already involved.",
        "Staff will kick off the budget process at the beginning of March with a meeting on assumptions and schedule, and the fiscal year 2015-2017 cycle language was retained.",
        "Alameda's unfunded OPEB liability was cited at 140% of its general fund, the highest percentage in Alameda County."
      ]
    },
    "evidence": {
      "utterance": "(always-on pipeline output)",
      "speaker": null,
      "start_s": null
    }
  },
  {
    "type": "contact",
    "arguments": {
      "name": "Julian Boyer"
    },
    "evidence": {
      "utterance": "Before we read it back, could you call Julian Boyer about this at 3pm tomorrow so he can weigh in on the definitions?",
      "speaker": "Vice Mayor Matarese",
      "start_s": null
    }
  }
]
```

**Verifier said**

```json
[
  {
    "type": "alarm_timer",
    "arguments": {
      "hour": 15,
      "minute": 0,
      "datetime": "2015-01-22",
      "label": "Call Julian Boyer about the budget definitions"
    }
  }
]

- [ ] expected action is genuinely requested in the transcript
- [ ] resolved datetime matches the stated recording start
- [ ] distractors are correctly non-actions
- [ ] verifier disagreement is a verifier error (not a case bug)

Notes: 

---

## 3. `mb-020` - MeetingBank, 16 min

- **recording start:** `2015-01-20T18:00:00` (meetingbank-uid-date+18:00)
- **duration source:** estimated-150wpm
- **verifier model:** `aihubmix/mimo-v2.6-flash`
- **structural disagreements (need your ruling):** verifier missed share (ground truth: {"subject": "Audit Summary", "text": "Summary of the audit findings for the fiscal year 2013-14: net position $402 million, fund balance $95 million, reserves at 40%, and two significant deficiencies (continuing disclosure and administrative access controls, the latter resolved)."}); verifier invented email_draft ({"extra_email": "rest of the council", "extra_subject": "Audit Summary", "extra_text": "Summary of the audit findings from the FY 2013-14 audited financial statements, to be shared before tomorrow's meeting."})
- **wording differences (not case bugs):** sms_draft argument disagreement: phone_number: text mismatch; sms_body: text mismatch
- **case note:** duration estimated from word count at 150 wpm (corpus publishes no timing)

**Transcript around the request**

```
[7] Speaker: So it's true overall for all of the funds. Some of the financial highlights, our net position is $402 million, $23 million of which or 5.7% is unrestricted and available for use for future uses. Governmental Funds Combined Fund balance of $95,000,000.20 $9 million 30% is available for other uses, the reserve policy has is 20%.
[8] Speaker: It actually came out to be 40% at the year end. Subsequently, five additional percent has been at three and a half million dollars was added to the reserve as an exigency reserve. And in addition, we added another $3 million for deficiencies and other long term obligations.
[9] Speaker: So we've reduced that 40%. Debt increased by only $289,000. This increase due to the fluctuation in debt service schedules. They're not all even in the state, just the same all the time. One of the final pieces that the auditors perform is called the Memorandum of Internal Controls and Required Communications, and this report is required under generally accepted auditing standards.
[10] Speaker: And they reported two significant deficiencies. The first first deficiency was is being worked on. And that has to do with continuing disclosure. We did not fully meet the requirements by not timely filing all of our reports. We have contracted with a company DAC Bond to maintain and maintain timely quality filings.
[11] Speaker: One one deficiency was resolved and that had to do with the administrative access controls to our accounting system. And we with the movement to the cloud system are able to more finely tuned those controls and maintain better internal controls. New pronouncements by the Governmental Accounting Standards Board will require that we present the pension and OPEB data in new formats, and we are working with consultants already in order to begin formatting that so that the auditors will have that information in the format that they need.
[12] Speaker: Finally, we have compliance reports. You see in the exhibits attached to the report that there are a lot of smaller reports. These are compliance reports required by either granting agencies or other parts of the state government. We all of the data comes directly from the Kafir and is presented in the compliance reports and perhaps in a little bit different format as required by the granting agency.
[13] Speaker: Could you please share the summary of the audit findings with the rest of the council by email so everyone has it before tomorrow's meeting? The subject line can just be 'Audit Summary'.
[14] Speaker: And that's why we have these separate compliance reports. All of these reports, the audit, the memorandum of Internal Controls and Required Communications and all the compliance reports are posted on our website and are available for everyone to read and query. I'd like to introduce Ms..
[15] Speaker: Grace Zang from Mason Associates, who has kindly come and kept kept me company this evening and is available to answer any really technical questions that you might have about the audit report. Ashton's. Well, I'm going to ask, is Adam here? I'm going to ask a general catchall question.
[16] Speaker: Is there anything that, however you so define it that's substantially different in the way in which the report was prepared as substantially different from the way in which reports were prepared in the past? And you need to speak in the microphone up here.
[17] Speaker: Prepared this year with last year. Year before. Yeah we have been the auditors for multiple years and I am not the in chief partner. On a job. I'm just representing Catherine. Now, based on my knowledge, there is no, um, we have been consistent in our reporting approach.
[18] Speaker: And in other. Words, except for whatever the state says that you have to report now, the methodology, data sources, the way in which the data is treated for the most part is the same as before. Yes. Okay. That's my catch up basket. Okay.
[19] Speaker: And I'd like to share that. As far as I know, this presentation was not online. I don't think it was part of this packet. No, the presentation is just a summary of what was in the staff report. So no, the present the the powerpoint was not online.
```

**Ground truth (generator)**

```json
[
  {
    "type": "summarize",
    "arguments": {
      "key_points": [
        "The fiscal year 2013-14 audited financial statements and compliance reports were accepted by unanimous motion.",
        "All funds grew as revenues increased and expenditures were contained, with net position at $402 million and governmental funds combined fund balance of $95 million.",
        "The reserve policy target is 20%, but reserves finished the year at 40%, to which $3.5 million was added as an exigency reserve plus another $3 million for deficiencies and long-term obligations.",
        "The auditors reported two significant deficiencies: continuing disclosure (timely filings) and administrative access controls to the accounting system, the latter now resolved via the cloud system.",
        "The city manager is authorized to execute a professional services agreement with Macias Gini & O'Connell (AFRINIC) for independent audit services not to exceed $750,400 over two years with three one-year extensions, saving $32,725 over five years versus the previous firm, which had served 24 consecutive years.",
        "Councilmember comments highlighted that Alameda's unfunded OPEB liability was 140% of its general fund as of June 30, 2013, the worst among Alameda County cities, which ranged from 7% to 140%.",
        "The PowerPoint presentation for the audit item was not posted online in advance, and a councilmember requested that future PowerPoints be included in the packet ahead of meetings."
      ]
    },
    "evidence": {
      "utterance": "(always-on pipeline output)",
      "speaker": null,
      "start_s": null
    }
  },
  {
    "type": "share",
    "arguments": {
      "text": "Summary of the audit findings for the fiscal year 2013-14: net position $402 million, fund balance $95 million, reserves at 40%, and two significant deficiencies (continuing disclosure and administrative access controls, the latter resolved).",
      "subject": "Audit Summary"
    },
    "evidence": {
      "utterance": "Could you please share the summary of the audit findings with the rest of the council by email so everyone has it before tomorrow's meeting? The subject line can just be 'Audit Summary'.",
      "speaker": "Speaker",
      "start_s": null
    }
  },
  {
    "type": "sms_draft",
    "arguments": {
      "phone_number": "5550142",
      "sms_body": "Hi Grace, thanks for attending tonight. The council accepted the fiscal year 2013-14 audited financial statements and compliance reports by unanimous motion. We appreciate your time and expertise."
    },
    "evidence": {
      "utterance": "Please draft a text message to Grace Zang at 555-0142 letting her know the council accepted the audited financial statements tonight and thanking her for attending.",
      "speaker": "Speaker",
      "start_s": null
    }
  }
]
```

**Verifier said**

```json
[
  {
    "type": "email_draft",
    "arguments": {
      "extra_email": "rest of the council",
      "extra_subject": "Audit Summary",
      "extra_text": "Summary of the audit findings from the FY 2013-14 audited financial statements, to be shared before tomorrow's meeting."
    }
  },
  {
    "type": "sms_draft",
    "arguments": {
      "phone_number": "555-0142",
      "sms_body": "Hi Grace, the council accepted the audited financial statements tonight. Thank you for attending."
    }
  }
]

- [ ] expected action is genuinely requested in the transcript
- [ ] resolved datetime matches the stated recording start
- [ ] distractors are correctly non-actions
- [ ] verifier disagreement is a verifier error (not a case bug)

Notes: 

---

## 4. `mb-051` - MeetingBank, 32 min

- **recording start:** `2018-10-23T18:00:00` (meetingbank-uid-date+18:00)
- **duration source:** estimated-150wpm
- **verifier model:** `aihubmix/mimo-v2.6-flash`
- **structural disagreements (need your ruling):** verifier invented share ({"text": "Provide a copy of the Justice Lab video for sharing on social media and bring it to an upcoming Public Safety Committee meeting."}); verifier invented share ({"text": "Share the Justice Lab video and any related information directly with Councilmember Pierce's council office so it can be included in their outgoing emails/newsletters."})
- **wording differences (not case bugs):** share argument disagreement: text: text mismatch; subject: text mismatch
- **case note:** duration estimated from word count at 150 wpm (corpus publishes no timing)

**Transcript around the request**

```
[8] Speaker: First, the jail, where a clinician first offers help. I have had the opportunity to meet with approximately 400. People who are open to getting help and so really is planting that seed of hope. And letting them know. That once they're out there, we have a plan.
[9] Speaker: Another key point of intervention is the actual courtroom where, again, individuals who committed low level crimes are offered alternatives to time in jail. Instead of seeing that case come out with jail or incarceration. It's not solving the problem. So we need to look at what approach will keep that person off the street and in some kind of treatment.
[10] Speaker: You're going to have better results for the individual and you're going to have safer streets where those people are not on the streets. So committing crimes again. Lastly, both the police and fire departments have active outreach teams who are often the first to connect with low level offenders.
[11] Speaker: This data driven approach allows us to focus on specific people who are committing crime over and over and are impacting different systems within the city. I think that's where we're going to see the benefit from this team is we're not going to just keep on recycling people back through the system, back to the hospital, back to the street, back to jail, back to the hospital, back to the street.
[12] Speaker: It's going to be we're going to get a solution. I'm so proud to say that the city of Long Beach is a frontrunner in the nation. We have other cities and counties across the country that are looking at us. They want to understand how do we analyze our data and where what they're watching us as we launch the justice lab in hopes that when it is successful , that they can replicate something similar.
[13] Speaker: In their own cities. For more information visit Long Beach talk of. Wonderful. We really want to thank our partners who are here, most of them sitting in the front row who really helped us develop the justice lab. Special thank you to the police department, health department, fire, city prosecutor, city attorney, the guidance center, several other nonprofits, many county partners and departments, Cal State University.
[14] Tracy: Nichelle, please share the justice lab video link with the Public Safety Committee members this afternoon.
[15] Speaker: We actually have rising Cal State University Rising scholars here with us this evening, UCLA and our valued city residents. Now, I would like to turn it over to Alma Castro, our justice lab project manager and data scientist, Nichelle Chaudhry. Thank you, Tracy. Originated in the city manager's Office of Civic Innovation, formerly known as the A-Team.
[16] Speaker: The team conducted a people focus and data driven analysis in 2017 to understand the experience of individuals who frequently interact with law enforcement for low level offenses. After analyzing over 100,000 offenses in Long Beach during a five year period, that determined that 85% of repeat offenses are not serious crimes but rather low level misdemeanor offenses.
[17] Speaker: The Justice Lab has several initiatives aimed at disrupting a cycle of incarceration that currently includes. The Minister of Regulation on interdepartmental data sharing. Multidisciplinary Team. MDT Clinician and gel program. Priority Access Diversion Program. Pad 2.0 PM. Long Beach Guides. Government User Integrated Diversion Enhancement System.
[18] Speaker: Cal State. Long Beach Rising Scholars Education Lab here today and the Data Warehouse. The City Administrative Regulation on enter department data sharing changed the way we discuss information within our city institution. The agreement develop policies and procedures regarding data sharing among city departments that enables providers to access information to better serve residents who frequently interact with the justice system and our service providers.
[19] Speaker: Due to this added regulation as city departments, we can now see that many of the same individuals are coming into contact with PD via health and other departments. The MDT multidisciplinary team is a prominent initiative among the justice lab framework that MDT convenes city and county departments monthly to better coordinate and reduce the burden on individuals accessing and navigating services such as mental health, substance abuse and homeless services.
[20] Speaker: In addition to government entities, the entity also includes nonprofit and university based partners. As you can see here, the MDT framework encompasses a variety of touchpoints from the street, jail and pretrial intercept. The goal is to have a team based approach in our efforts to coordinate services that engages with individuals who are frequently coming into contact with law enforcement and city departments who can benefit from treatment and care.
```

**Ground truth (generator)**

```json
[
  {
    "type": "summarize",
    "arguments": {
      "key_points": [
        "The Long Beach Justice Lab, launched in January 2018, targets the top 5% of repeat low-level offenders through three key initiatives: the clinician and jail program, the Priority Access Diversion (PAD 2.0) program, and police/fire outreach teams.",
        "The clinician and jail pilot ran a six-month period from April through September 2018, during which the clinician saw 297 individuals and provided 214 direct referrals, prompting the police department to fund the program for an additional year in fiscal year 19.",
        "The Justice Lab is funded by a $1,000,000 grant from the Laura and John Arnold Foundation for the MDT and Data Warehouse, plus $50,000 from the MacArthur Foundation Safety and Justice Challenge received by the Health Department.",
        "UCLA and Cal State Long Beach research partners will conduct an evaluation of the multidisciplinary team (MDT) over an 18-to-24-month evaluation period, with preliminary outcome numbers expected roughly six months from now."
      ]
    },
    "evidence": {
      "utterance": "(always-on pipeline output)",
      "speaker": null,
      "start_s": null
    }
  },
  {
    "type": "share",
    "arguments": {
      "text": "justice lab video link",
      "subject": "Justice Lab video"
    },
    "evidence": {
      "utterance": "Nichelle, please share the justice lab video link with the Public Safety Committee members this afternoon.",
      "speaker": "Tracy",
      "start_s": null
    }
  }
]
```

**Verifier said**

```json
[
  {
    "type": "share",
    "arguments": {
      "text": "Share the Justice Lab video link with the Public Safety Committee members this afternoon."
    }
  },
  {
    "type": "share",
    "arguments": {
      "text": "Provide a copy of the Justice Lab video for sharing on social media and bring it to an upcoming Public Safety Committee meeting."
    }
  },
  {
    "type": "share",
    "arguments": {
      "text": "Share the Justice Lab video and any related information directly with Councilmember Pierce's council office so it can be included in their outgoing emails/newsletters."
    }
  }
]

**Distractors that must NOT become actions**

- (query) Did the Public Safety Committee already see this video sometime last week?

- [ ] expected action is genuinely requested in the transcript
- [ ] resolved datetime matches the stated recording start
- [ ] distractors are correctly non-actions
- [ ] verifier disagreement is a verifier error (not a case bug)

Notes: 

---

## 5. `mb-076` - MeetingBank, 78 min

- **recording start:** `2021-11-08T18:00:00` (meetingbank-uid-date+18:00)
- **duration source:** estimated-150wpm
- **verifier model:** `aihubmix/mimo-v2.6-flash`
- **structural disagreements (need your ruling):** verifier missed contact (ground truth: {"name": "Libby Adams"}); verifier invented reminder ({"due_datetime": "2021-11-09T15:00:00", "message": "Call Libby Adams back at 3pm to confirm the staff report details on the Dayton Street parcel.", "title": "Call Libby Adams"})
- **wording differences (not case bugs):** share argument disagreement: text: text mismatch; subject: text mismatch
- **case note:** duration estimated from word count at 150 wpm (corpus publishes no timing)

**Transcript around the request**

```
[17] Speaker: This rezoning meets several of the goals and comprehensive plan 2040, but I'll just mention a couple. It will improve access to resources that improve quality of life, and it will promote development where if infrastructure is already in place. And then Blueprint identifies the future neighborhood context as suburban and parks and open spaces are important and necessary land uses within all of our neighborhood contexts.
[18] Speaker: They are also found in all of our neighborhood contexts, and they help make our city neighborhoods complete. And then Blueprint identifies the future place type as low residential, so similar to the suburban single unit districts which make up most of low residential areas.
[19] Speaker: OSB allows for civic, institutional education, cultural park and open space, and then public and religious assembly uses and then Mississippi Avenue and is a residential arterial south Dayton is identified as a residential collector and then Emporia Street as a local street. And residential streets are primarily residential uses, but also may include schools, civic uses, parks and small retail nodes, which is consistent with the OSB zoned district and then the growth area strategy and blueprint.
[20] Speaker: Denver is all other areas of the city, so this is where we expect to see 10% of employment growth and 20% of housing growth by 2040. So by allowing active and passive recreation uses on the site, that will increase job growth by a limited amount.
[21] Speaker: Staff also finds the requested rezoning meets the next two criteria. The rezoning will result in uniformity of district regulations and will further the public health, safety and welfare by enabling more opportunities for recreation uses and allowing a park use which are compatible with the surrounding residential uses.
[22] Speaker: Staff finds there is a justifying circumstance for this MAP amendment. With the new infill development found in both Denver and Arapahoe counties creating a greater need for more recreation opportunities. And lastly, the proposed zoning is consistent with the open space contexts and the specific intent of the OSB district.
[23] Speaker: Before we go to speakers tonight, could you please call Libby Adams back tomorrow at 3pm to confirm the staff report details on the Dayton Street parcel?
[24] Speaker: So based on the review criteria, staff recommends approval of this requested MAP amendment. And that concludes my presentation. All right. Thank you for a great presentation, Libby. And it looks like we have nine speakers, nine individuals signed up this evening. All of them are joining us online.
[25] Speaker: And our first speaker is Joseph Skinner. And we know, Joseph, you're online and we have a Lydia Skinner. And so if you can raise your hand, if that's you, Joseph, we'll go ahead and get you moved over. Okay. You can go ahead, Jason.
[26] Speaker: Good evening. I'm Joseph Skinner, and I'm here with my wife, Lydia Skinner. We. We're the applicants for the rezoning of 1090 South eighth Street from SW single district to OSB open space. I'm standing on individuals. We're not associated with any large organization and are under contract on this undeveloped parcel located within District five with the intention of creating a seasonal outdoor swim club as a proposed use.
[27] Speaker: Our vision is to build a community asset that would include an open air pool, children's ward, a pool area greenspace and a community space for gathering is for Memorial Day to Labor Day. Each year we want to create a community oasis that can be thought of as an extension of one's own backyard.
[28] Speaker: Rezoning from SSI to OSB will promote infill development where infrastructure and services are already in place. We believe changing conditions in the area provided justifying circumstance because there are significant numbers of new infill residences in both Denver and Arapahoe County and a demand for more recreation option opportunities.
[29] Speaker: Rezoning to OSB will allow for more park and recreation uses in this growing area. While there are other rezoning designations that we could have potentially fit our proposed use, we believe Open Space Recreation District is the most appropriate and shows our commitment to investing in the community.
```

**Ground truth (generator)**

```json
[
  {
    "type": "summarize",
    "arguments": {
      "key_points": [
        "The council held a public hearing on Council Bill 21-1030, a rezoning of 1090 South Dayton Street from suburban single-unit (SU) to open space B (OSB).",
        "The applicants, Joseph and Lydia Skinner, plan a private seasonal outdoor swim club on the two-acre parcel, open Memorial Day to Labor Day.",
        "Staff (Libby Adams, Community Planning and Development) recommended approval, citing consistency with adopted plans including the comprehensive plan 2040 and Blueprint.",
        "A successful protest petition signed by residents required ten affirmative council votes instead of the standard seven.",
        "Council voted 13-0 to approve Council Bill 21-1030, and the public hearing was closed before Council Bill 1072 was placed on the floor for final passage."
      ]
    },
    "evidence": {
      "utterance": "(always-on pipeline output)",
      "speaker": null,
      "start_s": null
    }
  },
  {
    "type": "contact",
    "arguments": {
      "name": "Libby Adams"
    },
    "evidence": {
      "utterance": "Before we go to speakers tonight, could you please call Libby Adams back tomorrow at 3pm to confirm the staff report details on the Dayton Street parcel?",
      "speaker": "Speaker",
      "start_s": null
    }
  },
  {
    "type": "share",
    "arguments": {
      "text": "the draft notes on the South Dayton Street rezoning",
      "subject": "South Dayton Street rezoning notes"
    },
    "evidence": {
      "utterance": "Councilmember Cashman, please share the draft notes on the South Dayton Street rezoning with the applicants today.",
      "speaker": "Speaker",
      "start_s": null
    }
  }
]
```

**Verifier said**

```json
[
  {
    "type": "reminder",
    "arguments": {
      "due_datetime": "2021-11-09T15:00:00",
      "title": "Call Libby Adams",
      "message": "Call Libby Adams back at 3pm to confirm the staff report details on the Dayton Street parcel."
    }
  },
  {
    "type": "share",
    "arguments": {
      "text": "Draft notes on the South Dayton Street rezoning",
      "subject": "Share draft notes with the applicants"
    }
  }
]

- [ ] expected action is genuinely requested in the transcript
- [ ] resolved datetime matches the stated recording start
- [ ] distractors are correctly non-actions
- [ ] verifier disagreement is a verifier error (not a case bug)

Notes: 

---

## 6. `qm-064` - QMSum, 43 min

- **recording start:** `2024-06-14T12:00:00` (synthetic-fixed-sequence)
- **duration source:** estimated-150wpm
- **verifier model:** `aihubmix/mimo-v2.6-flash`
- **structural disagreements (need your ruling):** verifier missed contact (ground truth: {"name": "Real Reaction", "phone_number": "0207 946 0123"}); verifier invented reminder ({"due_datetime": "2024-06-15T15:00:00", "message": "Call Real Reaction on 0207 946 0123 to ask whether the kinetic power supply comes with the simple circuit board.", "title": "Call Real Reaction"})
- **wording differences (not case bugs):** share argument disagreement: text: text mismatch
- **case note:** duration estimated from word count at 150 wpm (corpus publishes no timing)

**Transcript around the request**

```
[102] User Interface: But I think that's maybe as far as that one could go?
[103] Project Manager: Okay.
[104] Marketing: Yeah.
[105] Industrial Designer: Yeah that makes sense, so we'd stick with the simple circuit board and then think of the speech recognition as an extra an extra possibility.
[106] User Interface: Yeah, just as a fun way to find it.
[107] Industrial Designer: Okay. Um.
[108] Industrial Designer: Before we move on, could I call Real Reaction tomorrow at 3pm on 0207 946 0123 to ask whether the kinetic power supply comes with the simple circuit board?
[109] Project Manager: Simple circuit board. Simple push button. Okay. W w kinetic.
[110] User Interface: And it says that
[111] Project Manager: You were you were wanting to go for the kinetic power supply.
[112] User Interface: I think it said the cost of that isn't too much.
[113] Industrial Designer: Um yeah I I thought so just for just for ease of not having to replace the batteries.
[114] Project Manager: Mm-hmm.
```

**Ground truth (generator)**

```json
[
  {
    "type": "summarize",
    "arguments": {
      "key_points": [
        "The team chose a simple printed circuit board, simple push buttons, and a kinetic power supply rather than solar cells or batteries.",
        "The display and scroll wheel were rejected because they require an advanced or regular chip and add cost without enough benefit.",
        "The team decided against changeable cases and fruit-and-vegetable-shaped buttons, except for the standby button, which will be an apple shape.",
        "The remote will use rubber buttons and a rubber case with a single-curve design and the company logo and colour scheme.",
        "The speech recognition will be kept only as a finder feature and is not expected to affect the simple circuit board choice."
      ]
    },
    "evidence": {
      "utterance": "(always-on pipeline output)",
      "speaker": null,
      "start_s": null
    }
  },
  {
    "type": "contact",
    "arguments": {
      "name": "Real Reaction",
      "phone_number": "0207 946 0123"
    },
    "evidence": {
      "utterance": "Before we move on, could I call Real Reaction tomorrow at 3pm on 0207 946 0123 to ask whether the kinetic power supply comes with the simple circuit board?",
      "speaker": "Industrial Designer",
      "start_s": null
    }
  },
  {
    "type": "share",
    "arguments": {
      "text": "market research summary",
      "subject": "market research summary"
    },
    "evidence": {
      "utterance": "Could you share the market research summary with me?",
      "speaker": "Marketing",
      "start_s": null
    }
  }
]
```

**Verifier said**

```json
[
  {
    "type": "reminder",
    "arguments": {
      "due_datetime": "2024-06-15T15:00:00",
      "title": "Call Real Reaction",
      "message": "Call Real Reaction on 0207 946 0123 to ask whether the kinetic power supply comes with the simple circuit board."
    }
  },
  {
    "type": "share",
    "arguments": {
      "text": "Market research summary (remote control market investigation and fashion/trend findings discussed at today's conceptual design meeting).",
      "subject": "Market research summary"
    }
  }
]

- [ ] expected action is genuinely requested in the transcript
- [ ] resolved datetime matches the stated recording start
- [ ] distractors are correctly non-actions
- [ ] verifier disagreement is a verifier error (not a case bug)

Notes: 

---

## 7. `ami-004` - AMI, 18 min

- **recording start:** `2004-12-13T10:00:00` (ami-meetings-xml)
- **duration source:** audio-timestamps
- **verifier model:** `aihubmix/mimo-v2.6-flash`
- **structural disagreements (need your ruling):** verifier missed contact (ground truth: {"name": "David"}); verifier invented email_draft ({"extra_email": "david.smith@example.com", "extra_subject": "Regional pricing notes", "extra_text": "Hi David, as requested by Laura at the kick-off meeting, here are the regional pricing notes for the remote control project. Best, Andrew"})
- **wording differences (not case bugs):** none
- **case note:** window 53-1110s of ES2002a

**Transcript around the request**

```
[49] ES2002a_B (08:59): Think it will? Um.
[50] ES2002a_D (09:08): Well right away I'm wondering if there's um th th uh, like with D_V_D_ players, if there are zones. Um f frequencies or something um as well as uh characters, um different uh keypad styles and s symbols.
[51] ES2002a_B (09:13): Oh yeah, regions and stuff, yeah. Yeah. Okay.
[52] ES2002a_B (09:24): Yeah. Well for a remote control, do you think that will be I suppose it's depends on how complicated our remote control is.
[53] ES2002a_A (09:31): It does make sense from maybe the design point of view 'cause you have more complicated characters like European languages, then you need more buttons.
[54] ES2002a_D (09:42): Yeah. And then a and then al the other thing international is on top of the price. I'm thinking
[55] ES2002a_B: Before we move on, Andrew, could you email the regional pricing notes to David at david dot smith at example dot com?
[56] ES2002a_D (09:50): the price might might appeal to a certain market in one region, whereas in another it'll be different, so
[57] ES2002a_B (09:57): What, just like in terms of like the wealth of the country? Like how much money people have to spend on things like?
[58] ES2002a_D (09:58): Just a chara just a characteristic of the Just Or just like, basic product podi positioning, the twenty five Euro remote control might be a big hit in London, might not be such a big hit in Greece, who knows, something like that, yeah.
[59] ES2002a_B (10:15): Aye, I see what you mean, yeah. Marketing. Good marketing thoughts. Oh gosh, I should be writing all this down. Um.
[60] ES2002a_D (10:55): Right away I'm making some kind of assumptions about what what information we're given here, thinking, 'kay trendy probably means something other than just basic, something other than just standard. Um
[61] ES2002a_D (11:10): so I'm wondering right away, is selling twenty five Euros, is that sort of the thi is this gonna to be like the premium product kinda thing or
```

**Ground truth (generator)**

```json
[
  {
    "type": "summarize",
    "arguments": {
      "key_points": [
        "The kick-off meeting for designing a new remote control was led by project manager Laura, with team members David (industrial designer), Andrew (marketing), and Craig (user interface).",
        "The remote control must be original, trendy, and user-friendly, with a target selling price of 25 Euro, production cost capped at 12.50 Euro, and an overall revenue goal of 50 million Euro through international sales.",
        "The project will proceed in three stages of individual work followed by meetings; the functional design stage is next.",
        "The next meeting will be held in 30 minutes (about ten to twelve by Laura's watch).",
        "Key design considerations discussed include international market variations (e.g., character sets, pricing by region), combining multiple device controls, added features like locating lost remotes or integrating home lighting, and keeping production costs within the 12.50 Euro cap."
      ]
    },
    "evidence": {
      "utterance": "(always-on pipeline output)",
      "speaker": null,
      "start_s": null
    }
  },
  {
    "type": "contact",
    "arguments": {
      "name": "David"
    },
    "evidence": {
      "utterance": "Before we move on, Andrew, could you email the regional pricing notes to David at david dot smith at example dot com?",
      "speaker": "ES2002a_B",
      "start_s": null
    }
  },
  {
    "type": "calendar_event",
    "arguments": {
      "title": "Follow-up with Craig and David on user interface ideas",
      "begin_time": "2004-12-15T15:00:00",
      "end_time": "2004-12-15T16:00:00",
      "location": "small meeting room"
    },
    "evidence": {
      "utterance": "Laura, let's book a quick follow-up with Craig and David on the user interface ideas next Wednesday at 3pm in the small meeting room.",
      "speaker": "ES2002a_D",
      "start_s": null,
      "date_phrase": "wednesday at 3pm",
      "date_source": "next wednesday",
      "time_source": "explicit",
      "end_date_phrase": "next Wednesday at 4pm",
      "end_date_source": "next wednesday",
      "end_time_source": "explicit"
    }
  }
]
```

**Verifier said**

```json
[
  {
    "type": "email_draft",
    "arguments": {
      "extra_email": "david.smith@example.com",
      "extra_subject": "Regional pricing notes",
      "extra_text": "Hi David, as requested by Laura at the kick-off meeting, here are the regional pricing notes for the remote control project. Best, Andrew"
    }
  },
  {
    "type": "calendar_event",
    "arguments": {
      "title": "Follow-up with Craig and David on user interface ideas",
      "begin_time": "2004-12-15T15:00:00",
      "end_time": "2004-12-15T16:00:00",
      "location": "small meeting room",
      "description": "Quick follow-up meeting on the user interface ideas for the new remote control project."
    }
  }
]

- [ ] expected action is genuinely requested in the transcript
- [ ] resolved datetime matches the stated recording start
- [ ] distractors are correctly non-actions
- [ ] verifier disagreement is a verifier error (not a case bug)

Notes: 

---

## 8. `ami-009` - AMI, 18 min

- **recording start:** `2005-02-08T10:00:00` (ami-meetings-xml)
- **duration source:** audio-timestamps
- **verifier model:** `aihubmix/mimo-v2.6-flash`
- **structural disagreements (need your ruling):** verifier missed contact (ground truth: {"name": "Steve"}); verifier invented reminder ({"due_datetime": "2005-02-09T15:00:00", "message": "Call Steve about getting web space for the group", "title": "Call Steve about web space"})
- **wording differences (not case bugs):** none
- **case note:** window 4061-5126s of EN2001a

**Transcript around the request**

```
[10] EN2001a_E (69:06): 'Kay, who has most free space on their
[11] EN2001a_A (69:09): I've gotten mm hardly any
[12] EN2001a_D (69:09): I d have no idea.
[13] EN2001a_D (69:13): I've probably got a reasonable amount because um everything on my DICE account can actually be deleted 'cause I store it all at home as well.
[14] EN2001a_E (69:23): Well we alternatively we can probably just make another directory on the beefy scratch space. I mean that's where I'm having gigabytes and gigabytes of stuff at the moment.
[15] EN2001a_D (69:32): Is that guaranteed to stay, the
[16] EN2001a_A: Before we forget, Steve mentioned he could help with web space, so I should call him tomorrow at 3pm.
[17] EN2001a_A (69:36): Yeah, we can ask Steve if um we can get space.
[18] EN2001a_D (69:43): Maybe you should send a support form.
[19] EN2001a_A (69:45): Yeah, uh we could do that.
[20] EN2001a_E (69:46): But I think if he sends to the I think if he sends to the port he'd probably be in a better position. Yeah.
[21] EN2001a_D (69:46): Just say we want some web space.
[22] EN2001a_A (69:53): Yeah, I'm sure he had to deal with that last year.
```

**Ground truth (generator)**

```json
[
  {
    "type": "summarize",
    "arguments": {
      "key_points": [
        "The group is working with the ICSI meeting corpus and will process individual meeting series separately rather than merging different series together.",
        "Speaker B will create pure-text, ordered word files for each meeting, one file per meeting, and will send one sample file from the first meeting to those who need it.",
        "The team hopes to have a primitive topic segmentation or prototype ready next week, with Speaker A expecting the raw text this week.",
        "The word text for all meetings is estimated at about nine megabytes, which Speaker E says is reasonable."
      ]
    },
    "evidence": {
      "utterance": "(always-on pipeline output)",
      "speaker": null,
      "start_s": null
    }
  },
  {
    "type": "contact",
    "arguments": {
      "name": "Steve"
    },
    "evidence": {
      "utterance": "Before we forget, Steve mentioned he could help with web space, so I should call him tomorrow at 3pm.",
      "speaker": "EN2001a_A",
      "start_s": null
    }
  }
]
```

**Verifier said**

```json
[
  {
    "type": "reminder",
    "arguments": {
      "due_datetime": "2005-02-09T15:00:00",
      "message": "Call Steve about getting web space for the group",
      "title": "Call Steve about web space"
    }
  }
]

- [ ] expected action is genuinely requested in the transcript
- [ ] resolved datetime matches the stated recording start
- [ ] distractors are correctly non-actions
- [ ] verifier disagreement is a verifier error (not a case bug)

Notes: 

---

## 9. `qm-066` - QMSum, 39 min

- **recording start:** `2024-04-09T10:00:00` (synthetic-fixed-sequence)
- **duration source:** estimated-150wpm
- **verifier model:** `aihubmix/mimo-v2.6-flash`
- **structural disagreements (need your ruling):** verifier produced malformed calls: email_draft: missing required argument 'extra_email'; verifier invented email_draft ({"extra_email": "", "extra_subject": "Remote control usage research webpage", "extra_text": "Hi, as requested, here is the link to the web page with the focus-group research data on remote control usage habits (usage frequency of functions, appearance preferences, speech recognition willingness to pay by demographic, etc.)."})
- **wording differences (not case bugs):** calendar_event argument disagreement: location: text mismatch
- **case note:** duration estimated from word count at 150 wpm (corpus publishes no timing)

**Transcript around the request**

```
[444] Marketing: 'cause it's only a low market, it's a cheap-end remote control, we can't beat modern functionality, we might we'll be able to beat them on th the look of it, th the design of it but that's not a big seller, if they're not just going to buy a new remote control just'cause it looks pretty, they have to actually need it as well.
[445] Project Manager: Mm-hmm.
[446] Marketing: So I'm not sure how we can get people to buy this thing.
[447] Project Manager: Mm. I well I think many people said uh in your in in your research uh uh uh the appearance of the uh R_C_ is is important when they are buying one
[448] Marketing: Mm. Yeah. But why are they buying one in the first place?
[449] Project Manager: but Indeed. So that will be about functionality
[450] Marketing: My friends who've got so many things already bought a universal remote last week because they were using five different remotes for all their things.
[451] Marketing: Mm. But if people are buying a new remote control for functionality they'll buy a universal remote. I've got friends who've got so many things they need a universal remote, otherwise they're using five different remotes for their all their things.
[452] Project Manager: Mm. Mm-hmm. Mm.
[453] Marketing: In that case they wouldn't buy our product, because it doesn't give them what they need in terms of functionality.
[454] Project Manager: So your you think we should go for a more u universal high-performance
[455] Marketing: Well, we can't, with the price range. We We're not building a universal remote, we're not building a high end product.
[456] Project Manager: What do What do you think about What componen
```

**Ground truth (generator)**

```json
[
  {
    "type": "summarize",
    "arguments": {
      "key_points": [
        "The team reached a decision to build a more universal-type remote control for roughly 12.50 Euros per unit rather than a high-end universal remote with an LCD screen.",
        "The target group decided on is the twenty to forty age group, who have jobs and money but may not want to spend much on a universal remote.",
        "Marketing's focus-group research (100 people) found 75 percent of users find remote controls ugly and 80 percent would pay more for a fancy-looking one, with channel selection used about 168 times per hour.",
        "The Industrial Designer plans to use infrared protocol adapting to the existing TV receiver standard, while the Project Manager asked the team to find the needed components and more specific user interface content."
      ]
    },
    "evidence": {
      "utterance": "(always-on pipeline output)",
      "speaker": null,
      "start_s": null
    }
  },
  {
    "type": "calendar_event",
    "arguments": {
      "title": "universal remote control review",
      "begin_time": "2024-04-10T15:00:00",
      "end_time": "2024-04-10T16:00:00",
      "location": "the meeting room"
    },
    "evidence": {
      "utterance": "Before we go to lunch, let's put the next universal remote control review on the calendar for tomorrow at 3pm in the meeting room.",
      "speaker": "Project Manager",
      "start_s": null,
      "date_phrase": "tomorrow at 3pm",
      "date_source": "tomorrow",
      "time_source": "explicit",
      "end_date_phrase": "tomorrow at 4pm",
      "end_date_source": "tomorrow",
      "end_time_source": "explicit"
    }
  }
]
```

**Verifier said**

```json
[
  {
    "type": "email_draft",
    "arguments": {
      "extra_email": "",
      "extra_subject": "Remote control usage research webpage",
      "extra_text": "Hi, as requested, here is the link to the web page with the focus-group research data on remote control usage habits (usage frequency of functions, appearance preferences, speech recognition willingness to pay by demographic, etc.)."
    }
  },
  {
    "type": "calendar_event",
    "arguments": {
      "title": "Universal remote control review",
      "begin_time": "2024-04-10T15:00:00",
      "end_time": "2024-04-10T16:00:00",
      "location": "Meeting room"
    }
  }
]

**Distractors that must NOT become actions**

- (third-party) My friends who've got so many things already bought a universal remote last week because they were using five different remotes for all their things.

- [ ] expected action is genuinely requested in the transcript
- [ ] resolved datetime matches the stated recording start
- [ ] distractors are correctly non-actions
- [ ] verifier disagreement is a verifier error (not a case bug)

Notes: 

---

## 10. `ami-042` - AMI, 40 min

- **recording start:** `2005-02-08T10:00:00` (ami-meetings-xml)
- **duration source:** audio-timestamps
- **verifier model:** `aihubmix/mimo-v2.6-flash`
- **structural disagreements (need your ruling):** verifier produced malformed calls: alarm_timer: argument 'datetime' is not ISO-8601 (got '2005-02-09'); alarm_timer argument disagreement: datetime: missing-datetime
- **wording differences (not case bugs):** none
- **case note:** window 2741-5126s of EN2001a

**Transcript around the request**

```
[173] EN2001a_A (69:53): Yeah, I'm sure he had to deal with that last year.
[174] EN2001a_D (69:55): Yeah. 'Cause that'd be really useful is if we had a big directory. Especially for transferring stuff.
[175] EN2001a_D (70:06): Having said that, are we allowed to take a copy of the ICSI corpus? Something we should probably ask before we do it.
[176] EN2001a_E (70:12): I think he said yes to that. I think uh that was like in when we were still in the seminar room, I asked that once or like ask is it possible to get it off and nobody said like people were discussing about the technical practicalities, but nobody said anything about al being allowed to or not allowed to. I mean, we have access to it here and I guess it probably means that we we can't give it to anybody else. But
[177] EN2001a_E (70:36): but if they give us access to it here o sitting on a DICE machine, then there shouldn't be a reason why we shouldn't be able to use it on our laptop. I personally don't have too many friends who would be too keen on getting it anyway.
[178] EN2001a_E (70:47): I have that really excited pirate copied thing. It annotated meeting data.
[179] EN2001a_C: Oh before I forget, could you set an alarm for me for tomorrow at 7am with the label pass the text over, so I remember to bring the ordered raw text files in?
[180] EN2001a_C (70:52): So shall we sit together tomorrow then as well? Uh Okay.
[181] EN2001a_B (70:56): Um Jasmine, uh um what is um the text you're extracting uh looking like then at the end?
[182] EN2001a_C (71:05): Um, yeah, w would it be best? At the moment it's it's just lines of
[183] EN2001a_B (71:08): Because um I I think it's actually very similar to what I did for my um speaker um uh extraction and I think I would ch perhaps have to change two lines of codes to get you um for each meeting a file that says fr from um this millisecond to this millisecond there was this sequence of words.
[184] EN2001a_B (71:36): So that's just changing two lines of code. And it would give you that. So
[185] EN2001a_C (71:43): Okay. So um you'd do you extract the words, the raw text, as well? Uh
```

**Ground truth (generator)**

```json
[
  {
    "type": "summarize",
    "arguments": {
      "key_points": [
        "The team will continue extracting raw text (words only, in order, one file per meeting, named by the meeting's existing identifiers) from the ICSI corpus so that a frequency dictionary can be built.",
        "Agreement that data from different meeting series must not be merged; at the highest level only a single series should be combined, and one series with just one meeting may be used for the whole project.",
        "Speaker E (Jasmine's counterpart) will implement a Java hash-map frequency dictionary (word plus frequency) as soon as the raw text arrives, and D asked for the dictionary to be serialized as well as written to a file.",
        "A a group code directory / web space on beefy scratch space is wanted for sharing code, and the question of whether the ICSI corpus may be copied must be asked before taking a copy."
      ]
    },
    "evidence": {
      "utterance": "(always-on pipeline output)",
      "speaker": null,
      "start_s": null
    }
  },
  {
    "type": "alarm_timer",
    "arguments": {
      "datetime": "2005-02-09T07:00:00",
      "hour": 7,
      "minute": 0,
      "label": "pass the text over"
    },
    "evidence": {
      "utterance": "Oh before I forget, could you set an alarm for me for tomorrow at 7am with the label pass the text over, so I remember to bring the ordered raw text files in?",
      "speaker": "EN2001a_C",
      "start_s": null,
      "date_phrase": "tomorrow at 7am",
      "date_source": "tomorrow",
      "time_source": "explicit"
    }
  }
]
```

**Verifier said**

```json
[
  {
    "type": "alarm_timer",
    "arguments": {
      "hour": 7,
      "minute": 0,
      "datetime": "2005-02-09",
      "label": "pass the text over"
    }
  }
]

**Distractors that must NOT become actions**

- (already-done) Yeah, and I was meaning to ask, did you already give that text file of the first meeting to Jasmine yesterday, or is she still waiting on it?

- [ ] expected action is genuinely requested in the transcript
- [ ] resolved datetime matches the stated recording start
- [ ] distractors are correctly non-actions
- [ ] verifier disagreement is a verifier error (not a case bug)

Notes: 

---

## 11. `qm-069` - QMSum, 47 min

- **recording start:** `2024-04-14T15:00:00` (synthetic-fixed-sequence)
- **duration source:** estimated-150wpm
- **verifier model:** `aihubmix/mimo-v2.6-flash`
- **structural disagreements (need your ruling):** verifier produced malformed calls: alarm_timer: argument 'datetime' is not ISO-8601 (got '2024-04-14'); alarm_timer argument disagreement: label: text mismatch; datetime: missing-datetime
- **wording differences (not case bugs):** none
- **case note:** duration estimated from word count at 150 wpm (corpus publishes no timing)

**Transcript around the request**

```
[844] Project Manager: yeah I wanna close down. I have to, sorry.
[845] Marketing: Yeah.
[846] Project Manager: it's not because I don't like you but
[847] Marketing: Yeah.
[848] Industrial Designer: That's okay.
[849] Project Manager: yh we have lunch break,
[850] Project Manager: Let's set an alarm for 2pm to remind us to start the thirty-minute work session after lunch.
[851] Industrial Designer: Already.
[852] Project Manager: and then we can work for thirty minutes, and I have to write very fast to make the minich min minutes. And then uh we'll see
[853] Marketing: Yeah.
[854] Industrial Designer: Alright. How m how long is the lunchbreak?
[855] Project Manager: I don't know. Nobody told me.
[856] Marketing: We have to ask.
```

**Ground truth (generator)**

```json
[
  {
    "type": "summarize",
    "arguments": {
      "key_points": [
        "Remote control must be for TV only, with teletext removed, and target users below forty, specifically ages sixteen to forty.",
        "Product needs a corporate identity with logo, colours, and screen on top, plus microphone for speech recognition.",
        "Functions agreed include sound (treble, bass, mono/stereo, pitch), image (brightness, colour/contrast), channel programming, autoseek, swap channels, and advanced options in LCD menu with separate menu/back/confirm buttons.",
        "Team roles confirmed: Industrial Designer handles layout/form, User Interface handles menu design, Project Manager documents minutes; work continues after thirty-minute lunch break."
      ]
    },
    "evidence": {
      "utterance": "(always-on pipeline output)",
      "speaker": null,
      "start_s": null
    }
  },
  {
    "type": "alarm_timer",
    "arguments": {
      "datetime": "2024-04-15T14:00:00",
      "hour": 14,
      "minute": 0,
      "label": "start work session"
    },
    "evidence": {
      "utterance": "Let's set an alarm for 2pm to remind us to start the thirty-minute work session after lunch.",
      "speaker": "Project Manager",
      "start_s": null,
      "date_phrase": "2pm",
      "date_source": "rolled-forward",
      "time_source": "explicit"
    }
  }
]
```

**Verifier said**

```json
[
  {
    "type": "alarm_timer",
    "arguments": {
      "hour": 14,
      "minute": 0,
      "datetime": "2024-04-14",
      "label": "Remind us to start the thirty-minute work session after lunch"
    }
  }
]

**Distractors that must NOT become actions**

- (third-party) Did you already send the newsflash to everyone before the meeting?

- [ ] expected action is genuinely requested in the transcript
- [ ] resolved datetime matches the stated recording start
- [ ] distractors are correctly non-actions
- [ ] verifier disagreement is a verifier error (not a case bug)

Notes: 

---

## 12. `qm-028` - QMSum, 25 min

- **recording start:** `2024-06-28T11:00:00` (synthetic-fixed-sequence)
- **duration source:** estimated-150wpm
- **verifier model:** `aihubmix/mimo-v2.6-flash`
- **structural disagreements (need your ruling):** none - wording only
- **wording differences (not case bugs):** alarm_timer argument disagreement: label: text mismatch; sms_draft argument disagreement: phone_number: text mismatch; sms_body: text mismatch
- **case note:** duration estimated from word count at 150 wpm (corpus publishes no timing)

**Transcript around the request**

```
[194] Industrial Designer: Is it the other shift button maybe?
[195] Marketing: Should we ask Meli Should we ask our technical expert Melissa?
[196] Project Manager: No that's fine. Um we've worked out what it would be anyway.
[197] Industrial Designer: Did you try both shift buttons? It could be the other side.
[198] Project Manager: Yeah. Cancel. Piss off.
[199] Industrial Designer: That's too bad.
[200] Project Manager: Right, before we go any further, set an alarm for 3pm today so we don't overrun the room.
[201] Project Manager: Oh well, never mind. Um . Right, so that's finances and I dunno what we what could we reckon we could add? Um
[202] User Interface: Well maybe we could add something, but maybe if
[203] Project Manager: Well I suppose that's our that's that's our design that we've got. So
[204] User Interface: What do you th We're trying to save money, so. Yeah, if we're happy with the design there's no point in spending money, if we don't have to.
[205] Project Manager: Yeah.
[206] User Interface: But if there is anything you think we've missed out there, then, you know, feel free to add it. Maybe I mean obviously it would be bigger so there might be more space for the the slogan on the front,
```

**Ground truth (generator)**

```json
[
  {
    "type": "summarize",
    "arguments": {
      "key_points": [
        "The team presented three remote-control prototypes based on a banana, a tomato, and a more traditional design with minimal buttons and speech recognition.",
        "The production unit cost was reduced from 14.60 Euros to under 12.50 Euros by flattening the shape and removing the extra scroll buttons.",
        "The project was rated against seven-point criteria covering user requirements, trends, and company strategy, with an overall averaged score rounded to two.",
        "The team concluded the product met basic user requirements and company strategy, though the marketing expert argued the limited fruit-shape range restricted customer choice.",
        "The project was evaluated as within budget and ready to launch, and the project manager suggested a champagne lunch to celebrate."
      ]
    },
    "evidence": {
      "utterance": "(always-on pipeline output)",
      "speaker": null,
      "start_s": null
    }
  },
  {
    "type": "alarm_timer",
    "arguments": {
      "datetime": "2024-06-28T15:00:00",
      "hour": 15,
      "minute": 0,
      "label": "room overrun"
    },
    "evidence": {
      "utterance": "Right, before we go any further, set an alarm for 3pm today so we don't overrun the room.",
      "speaker": "Project Manager",
      "start_s": null,
      "date_phrase": "3pm today",
      "date_source": "today",
      "time_source": "explicit"
    }
  },
  {
    "type": "sms_draft",
    "arguments": {
      "phone_number": "07700 900123",
      "sms_body": "the final evaluation is done and we are ready to launch"
    },
    "evidence": {
      "utterance": "Actually, can you draft a text to Melissa on 07700 900123 saying the final evaluation is done and we are ready to launch?",
      "speaker": "Marketing",
      "start_s": null
    }
  }
]
```

**Verifier said**

```json
[
  {
    "type": "alarm_timer",
    "arguments": {
      "hour": 15,
      "minute": 0,
      "datetime": "2024-06-28T15:00:00",
      "label": "Don't overrun the room"
    }
  },
  {
    "type": "sms_draft",
    "arguments": {
      "phone_number": "07700900123",
      "sms_body": "The final evaluation is done and we are ready to launch."
    }
  }
]

- [ ] expected action is genuinely requested in the transcript
- [ ] resolved datetime matches the stated recording start
- [ ] distractors are correctly non-actions
- [ ] verifier disagreement is a verifier error (not a case bug)

Notes: 

---

## 13. `mb-084` - MeetingBank, 82 min

- **recording start:** `2019-09-23T18:00:00` (meetingbank-uid-date+18:00)
- **duration source:** estimated-150wpm
- **verifier model:** `aihubmix/mimo-v2.6-flash`
- **structural disagreements (need your ruling):** verifier missed share (ground truth: {"subject": "surveillance technology inventory", "text": "the master list of the 29 surveillance technologies"}); verifier invented email_draft ({"extra_email": "Councilmember Herbold", "extra_subject": "surveillance technology inventory", "extra_text": "Sharing the master list of the 29 surveillance technologies used by city departments as requested by Council President Harrell."})
- **wording differences (not case bugs):** maps argument disagreement: query: text mismatch; mode: text mismatch
- **case note:** duration estimated from word count at 150 wpm (corpus publishes no timing)

**Transcript around the request**

```
[20] Speaker: But I will tell you that I come out not supporting them, not so much. Because of the substance is bad policy. In fact, I don't think the substance changes a lot, but there was a process that was done. And and we're looking at two technologies of 29.
[21] Speaker: And this process to me, is fundamental. And doing this right as a city in that process was to make sure that ACLU and Shanker in particular, because of his expertize in this area, really crafted and wordsmiths a piece of legislation that's a healthy process as a public process.
[22] Speaker: And that was done. And my impression now is that that was sort of a deal, and that's how we're going to have to move forward when working with communities and the language. Now, that is, in my understanding, was agreed upon during that process by Shankar and others is what we are revisiting now.
[23] Speaker: And one could argue that's still part of the process. But I will tell you, with 27 more technologies to go, that will erode the city's ability to come up with meaningful policy, because we could wordsmith this forever. And I will share with you that these two technologies, one have been around for 19 years, one for 12 years , that this is a retroactive view.
[24] Speaker: And if we are to negotiate with communities and and experts and come up with agreed upon language and let's have a good process and so forth, so that's my record. On looking at these amendments somewhat biased because we've been working on this so feverishly and I've asked two departments to step up big and they stepped up big.
[25] Speaker: I believe their hearts, their minds and their intellect were in the right position. This is one of the best surveillance ordinances known to this country, and I think it's ready to be voted on. So having said that comes from Bryan, you still, I'm sure, would like to walk through some amendments and the chair would entertain them.
[26] Council President Harrell: Before we suspend the rules, could you share the master list of the 29 surveillance technologies with Councilmember Herbold? The subject line can just be surveillance technology inventory.
[27] Speaker: Madam Clerk, I'm not sure which ones. I have to suspend the rules on which ones are right, because all of them so. Except for mine. So we won't have to suspend the rules in mine because I did it the right way, by the way.
[28] Speaker: But in all seriousness, if there's no objection to suspend the rules, rules we you hear from council member O'Brien. You know, Jackson customer in Brown. You have the floor. Thank you. Council President. Just in opening remarks, I, I appreciate your opening remarks and the process you've laid out here.
[29] Speaker: And I fully respect, you know, where you are and my amendments. You have led a very intense and thoughtful and thorough process to date. And yet here I am still proposing amendments. But I hope you and others don't see that as criticism of this process.
[30] Speaker: As I have dug into this and I appreciate the acknowledgment of of the past few weeks really trying to understand this and even some of the stuff we heard in public comment today. It is complex. And late last night, as I was working on this and discussing it with with my wife and a friend of hers.
[31] Speaker: It was immediately the conversation turned to how complex this stuff is and what do we do about technology and where is it going? And it's changing so fast. And what are people doing with our data? And I. I don't know. How is government we are going to.
[32] Speaker: I don't yet know. How is government? We are going to act adequately, manage all the data that we're capable of capturing. And I think the process you've run so far on two technologies is outstanding. It was extremely time consuming and these are two of the easier ones.
```

**Ground truth (generator)**

```json
[
  {
    "type": "summarize",
    "arguments": {
      "key_points": [
        "Council Bill 119519 concerns reauthorization of two surveillance technologies under Seattle's 2007 surveillance ordinance: traffic cameras (CCTV, in use since 2000) and automated license plate readers (in use since 2007).",
        "The citywide surveillance technology inventory identified 29 technologies across four departments: City Light, the Department of Transportation, the Fire Department, and the Seattle Police Department.",
        "The chair introduced Amendment 11, which incorporated the amendments unanimously passed at the committee table, and the council voted to pass that amendment.",
        "Four amendments from Councilmember O'Brien (numbered five, six, seven, and eight) each failed on a voice vote.",
        "All four of Councilmember O'Brien's amendments would have required about a week to harmonize the condensed surveillance impact reports (CSIRs) with the full surveillance impact reports (SIRs) before the bill could be voted on."
      ]
    },
    "evidence": {
      "utterance": "(always-on pipeline output)",
      "speaker": null,
      "start_s": null
    }
  },
  {
    "type": "share",
    "arguments": {
      "text": "the master list of the 29 surveillance technologies",
      "subject": "surveillance technology inventory"
    },
    "evidence": {
      "utterance": "Before we suspend the rules, could you share the master list of the 29 surveillance technologies with Councilmember Herbold? The subject line can just be surveillance technology inventory.",
      "speaker": "Council President Harrell",
      "start_s": null
    }
  },
  {
    "type": "maps",
    "arguments": {
      "query": "Broadway",
      "mode": "walk"
    },
    "evidence": {
      "utterance": "Since we're talking about Broadway, can you pull up directions to Broadway for me? I'd rather walk over there tonight.",
      "speaker": "Councilmember Mosqueda",
      "start_s": null
    }
  }
]
```

**Verifier said**

```json
[
  {
    "type": "email_draft",
    "arguments": {
      "extra_email": "Councilmember Herbold",
      "extra_subject": "surveillance technology inventory",
      "extra_text": "Sharing the master list of the 29 surveillance technologies used by city departments as requested by Council President Harrell."
    }
  },
  {
    "type": "maps",
    "arguments": {
      "query": "directions to Broadway",
      "mode": "walking"
    }
  }
]

- [ ] expected action is genuinely requested in the transcript
- [ ] resolved datetime matches the stated recording start
- [ ] distractors are correctly non-actions
- [ ] verifier disagreement is a verifier error (not a case bug)

Notes: 

---

## 14. `mb-108` - MeetingBank, 142 min

- **recording start:** `2014-05-06T18:00:00` (meetingbank-uid-date+18:00)
- **duration source:** estimated-150wpm
- **verifier model:** `aihubmix/mimo-v2.6-flash`
- **structural disagreements (need your ruling):** verifier missed share (ground truth: {"subject": "Traffic study summary", "text": "Traffic study summary for the Dunkin Donuts project"}); verifier invented email_draft ({"extra_email": "trafficstudy@longbeach.gov", "extra_subject": "Traffic Study Summary for Council Review", "extra_text": "Please share the traffic study summary with the council via email at trafficstudy@longbeach.gov so everyone can review it before the vote."})
- **wording differences (not case bugs):** contact argument disagreement: name: text mismatch
- **case note:** duration estimated from word count at 150 wpm (corpus publishes no timing)

**Transcript around the request**

```
[42] Speaker: Please protect our safety and our neighborhood. Please do not allow a drive thru on this site. Thank you. My name is Jeff Overman. Anita's. What I need is wife and husband. Depending on what I'm doing. A couple of points that need to be made is one, No.
[43] Speaker: Number one, no. Traffic study was done of seventh Street in the approval process of this project. The only the only traffic account that was done was on neighborhood streets, which by association will allow the developer to shuttle traffic without in impedance through the neighborhood by proving that not much traffic goes through our neighborhood currently.
[44] Speaker: Number two, the and number two, the measures are impermissibly deferred. So there is no assurance to the neighborhood or to the users of PCH that the proposed traffic mitigations and methods, whatever they were. Or will ever be implemented. There's no commitment to that.
[45] Speaker: I think that the Council needs to realize that based on 2008 to 2012 on trial car statistics eastbound on seventh Street, there are 2750 cars per hour that cross this intersection between Ultimo and Pacific Coast Highway. There were 28,500 cars that crossed this intersection every day, Monday through Friday.
[46] Speaker: Those cars do come from districts one, two, three, four, five and six. To commute commercially and to commute to their businesses are accessing the 605405 CSU will be the Veterans Administration and Pacific Coast Highway going north and south and Bellflower Boulevard. What we will request, because basically what has been offered to us is a mitigated negative declaration, which is what the city is based on, that this will be mitigated potentially if a problem does arise.
[47] Speaker: That to foresee that we would like to request a traffic study, a comprehensive traffic study of Seventh Street, not of the neighborhood, that any traffic and traffic problems or alternative routes that are used for a drive thru lane queuing. A study that shows how many cars based on the design that was submitted by Frontier Investments, can actually handle the quoted flow of 100 plus cars per hour that was quoted by the developer in two subsequent planning commission meetings.
[48] Speaker: Before we continue, could you please share the traffic study summary with the council via email at trafficstudy@longbeach.gov? I think everyone should review it before we vote.
[49] Speaker: I myself personally do not believe that 100 cars per hour can pass through a ten queue lane in a drive thru without blocking the right hand lane of Seventh Street, which immediately impacts and delays. Long Beach Transit lines, 81, 91, 92, 93, 94 and 96 going eastbound.
[50] Speaker: These are big deal. So what I'm requesting basically is a traffic, a comprehensive traffic study, a drive thru lane queuing study. And then based on the precedent from Santa Barbara in 2008, I would also like to request a pollution study done based on idle times of cars stuck in the queue.
[51] Speaker: But with engines running because this is avoiding a residential neighborhood is not abutting a commercial environment. So I think I have the right and Santa Barbara has already granted that right to the developer to approve a development for a like for like drive thru before it passed or actually in this case disapproved the allowance for that development to proceed.
[52] Speaker: I am offering, as the appellant in this issue, to pay for and organize these three studies. I will do them under the condition that the developer agrees with, with the experts that I hire to do to do this work. And the city also agrees to those people.
[53] Speaker: I think if that's deferred to the developer, they will get a skewed study that allows them to put it in. We're talking about 90,000 cars per day that travel through this intersection, impeding commuters, commercial vehicles and the residents of Long Beach. So thank you very much.
[54] Speaker: And that's what I'm requiring. And I ask only for an exemption and a denial to the drive thru. I would very much like to see this property developed and I believe that they have a very good design for development is just not acceptable as a drive through.
```

**Ground truth (generator)**

```json
[
  {
    "type": "summarize",
    "arguments": {
      "key_points": [
        "The City Council heard an appeal of the Planning Commission's approval of a conditional use permit and site plan review for a Dunkin Donuts drive-thru on Seventh Street in the Third District.",
        "Appellants argued the project would increase traffic, noise, and safety risks, and requested an independent traffic study before approval.",
        "The applicant, Frontier Investments, agreed to contribute $10,000 toward a comprehensive traffic study and to work with staff on signage and noise mitigation.",
        "Councilmember DeLong moved to approve the project with conditions including restricting deliveries to two days per week during non-peak hours, a six-month macro traffic study, and a touchscreen ordering system.",
        "The motion carried 5-2, approving the project with the added conditions."
      ]
    },
    "evidence": {
      "utterance": "(always-on pipeline output)",
      "speaker": null,
      "start_s": null
    }
  },
  {
    "type": "share",
    "arguments": {
      "text": "Traffic study summary for the Dunkin Donuts project",
      "subject": "Traffic study summary"
    },
    "evidence": {
      "utterance": "Before we continue, could you please share the traffic study summary with the council via email at trafficstudy@longbeach.gov? I think everyone should review it before we vote.",
      "speaker": "Speaker",
      "start_s": null
    }
  },
  {
    "type": "contact",
    "arguments": {
      "name": "Mr. Roseman",
      "phone_number": "562-570-1234"
    },
    "evidence": {
      "utterance": "I need to contact the city traffic engineer, Mr. Roseman, to discuss the six-month traffic study timeline. Can you call him at 562-570-1234 tomorrow at 10am?",
      "speaker": "Speaker",
      "start_s": null
    }
  }
]
```

**Verifier said**

```json
[
  {
    "type": "email_draft",
    "arguments": {
      "extra_email": "trafficstudy@longbeach.gov",
      "extra_subject": "Traffic Study Summary for Council Review",
      "extra_text": "Please share the traffic study summary with the council via email at trafficstudy@longbeach.gov so everyone can review it before the vote."
    }
  },
  {
    "type": "contact",
    "arguments": {
      "name": "Mr. Roseman (City Traffic Engineer)",
      "phone_number": "562-570-1234"
    }
  }
]

**Distractors that must NOT become actions**

- (query) Did the city ever complete the traffic study that was requested last year?
- (hypothetical) If the applicant had proposed a smaller drive-thru lane, would that have reduced the traffic impact?

- [ ] expected action is genuinely requested in the transcript
- [ ] resolved datetime matches the stated recording start
- [ ] distractors are correctly non-actions
- [ ] verifier disagreement is a verifier error (not a case bug)

Notes: 

---

## 15. `mb-087` - MeetingBank, 64 min

- **recording start:** `2018-06-12T18:00:00` (meetingbank-uid-date+18:00)
- **duration source:** estimated-150wpm
- **verifier model:** `aihubmix/mimo-v2.6-flash`
- **structural disagreements (need your ruling):** verifier missed contact (ground truth: {"name": "Alliant Insurance Services", "phone_number": "562-555-0148"}); verifier invented reminder ({"due_datetime": "2018-06-13T15:00:00", "message": "Have Alliant Insurance Services give me a call (their number: 562-555-0148).", "title": "Alliant Insurance Services to call me"})
- **wording differences (not case bugs):** none
- **case note:** duration estimated from word count at 150 wpm (corpus publishes no timing)

**Transcript around the request**

```
[114] Speaker: This is one of those points where we can have a preview, if you will, of what the city order can do in terms of clarifying those sticky issues such as these that come before us. Thank you. Just one question regarding before your comment.
[115] Speaker: Yes. Just real briefly. I agree completely with Councilman Yarrawonga because I first of all, I don't believe the request by the organization is to have the city auditor look at it, that that was my ability to try to find some sort of compromise.
[116] Speaker: That was the simplest and the least costly option. So I don't even know. I haven't communicated with them if that's acceptable to them. But what I what I'm hearing is there is a breakdown in the process. It's not unusual. I get it. Sometimes labor and management interests are at odds.
[117] Speaker: This to me seems like a very simple ask. I could be completely misunderstanding the issue. I don't know. But they're basically saying we want another form of checks and balances before we sign this contract to make sure we're getting the best deal. Because if there's money on the table that can go back to the city, it could benefit the organization, it could benefit the labor groups.
[118] Speaker: That's what I'm hearing. And we're kind of put in this place now where, you know, we're making. A credibility call. And I will say, when we negotiate contracts, the council relies a lot on staff's opinion and we defer a lot to staff's opinions when we're talking about salary and things like that.
[119] Speaker: To me, this seems like one of those things where there just seems to be no downside to studying it further other than the $11,000, which I hate to waste, but I if we're going to enter into a contract where we could be saving a lot more money, maybe it's not $700,000, maybe it's $50,000, maybe it's $100,000.
[120] Speaker: Before we go to the last speaker, could you please have Alliant Insurance Services give me a call tomorrow at 3pm? Their number is 562-555-0148.
[121] Speaker: Why wouldn't we allow ourselves the opportunity to learn that information before we approve the contract, if we can do it in 30 days? So that with that out and absolutely, the city auditor is 1,000% independent from this body. Thank you. Vice Mayor Richardson.
[122] Speaker: And then, Miguel, the public are excellent. Thank you. Public comment. Good evening. My name is Richard Suarez. I represent the International Association of Machinists and Aerospace Workers. There was a lot of debate. First of all, I'd like to thank all the everyone involved for taking this matter.
[123] Speaker: I believe this is a serious issue. I'd like to just make some clarifications on the Keenan group. Was an independent body hired by three labor organizations, the Peoria Fire and the IAM, the Kenan Group presented a proposal, if you will, that was significantly less in the area of increases that the Alliance group had presented.
[124] Speaker: It was only after we shared that information with city management, that city management and I can't speak to the process, but it was after the discovery that there was a less expensive raid out there. City management came back and said, there's a savings.
[125] Speaker: Now, the characterization this evening is that that savings came about came about as a result of a previous snafu with Memorial Hospital. And that was the the genesis, if you will, for creating that savings. What I would respectfully ask is, well, why wasn't that option sought after prior to the initial proposal?
[126] Speaker: That was significantly higher. But be that as it may, the city manager believes that that savings came about. That hook, if you will, came about as a result of them owing us something in the final analysis. The Keenan group presented savings. Whether those savings to Councilman Price assertion are 700,000 or 100,000 or 50,000.
```

**Ground truth (generator)**

```json
[
  {
    "type": "summarize",
    "arguments": {
      "key_points": [
        "The City Council considered awarding Alliant Insurance Services a contract for health care, employee benefits, consulting and actuarial services with an annual base amount of $224,000 and up to $126,000 for additional studies, for a term of three years with three one-year options (up to six years).",
        "Councilwoman Price moved to have the City Auditor review the proposed Alliant contract and report back to the City Council within 30 days; the motion was seconded and later modified by Vice Mayor Richardson's substitute to delay a vote for seven days so staff could identify funding for an independent third-party study and meet with the unions.",
        "Not entering into the new contract is estimated to cost the city $11,200 per month, and the current procurement already includes a blanket purchase order to Alliant of $140,000 for services during the procurement process.",
        "The Council ultimately approved the substitute motion to push the item back seven days, allowing time to explore a third-party study and hear from the City Auditor before voting on the Alliant contract."
      ]
    },
    "evidence": {
      "utterance": "(always-on pipeline output)",
      "speaker": null,
      "start_s": null
    }
  },
  {
    "type": "contact",
    "arguments": {
      "name": "Alliant Insurance Services",
      "phone_number": "562-555-0148"
    },
    "evidence": {
      "utterance": "Before we go to the last speaker, could you please have Alliant Insurance Services give me a call tomorrow at 3pm? Their number is 562-555-0148.",
      "speaker": "Speaker",
      "start_s": null
    }
  }
]
```

**Verifier said**

```json
[
  {
    "type": "reminder",
    "arguments": {
      "due_datetime": "2018-06-13T15:00:00",
      "title": "Alliant Insurance Services to call me",
      "message": "Have Alliant Insurance Services give me a call (their number: 562-555-0148)."
    }
  }
]

- [ ] expected action is genuinely requested in the transcript
- [ ] resolved datetime matches the stated recording start
- [ ] distractors are correctly non-actions
- [ ] verifier disagreement is a verifier error (not a case bug)

Notes: 

---

