package com.fantamomo.slack.cia.slack

import com.fantamomo.slack.cia.data.Config


object DevPeople {
    private val people = listOf(
        SlackProfile.Details("U0DEV00001", "Ada", "Ada Lovelace", "ada", "Analytical Engine Whisperer", "she/her", "Debugging the loom", ":computer:", null, null, "Europe/London", "Greenwich Mean Time", false),
        SlackProfile.Details("U0DEV00002", "grace.h", "Grace Hopper", "grace", "Rear Admiral of Compilers", "she/her", "On vacation", ":palm_tree:", null, null, "America/New_York", "Eastern Standard Time", false),
        SlackProfile.Details("U0DEV00003", "Linus", "Linus Torvalds", "linus", null, null, null, null, null, null, "America/Los_Angeles", "Pacific Standard Time", false),
        SlackProfile.Details("U0DEV00004", "Margaret Hamilton with a very long display name", "Margaret Hamilton", "margaret", "Lead of the Apollo on-board flight software team at the MIT Instrumentation Laboratory", null, null, null, null, null, "Asia/Tokyo", "Japan Standard Time", false),
        SlackProfile.Details("U0DEV00005", "Alan", "Alan Turing", "alan", "Codebreaker", "he/him", "In a huddle", ":headphones:", null, null, "Europe/Vienna", "Central European Time", false),
        SlackProfile.Details("U0DEV00006", "old account", null, "gone", null, null, null, null, null, null, null, null, true),
    ).associateBy { it.id }

    fun details(id: String): SlackProfile.Details? = if (Config.DEV_LOGIN) people[id] else null

    fun person(id: String): SlackProfile.Person? = details(id)?.let { SlackProfile.Person(it.id, it.name, it.imageUrl) }
}
