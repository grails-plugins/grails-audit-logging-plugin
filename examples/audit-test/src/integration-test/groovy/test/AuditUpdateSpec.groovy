/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
*/
package test

import grails.plugins.orm.auditable.AuditLogContext
import grails.testing.mixin.integration.Integration
import groovy.json.JsonSlurper
import groovy.util.logging.Slf4j
import org.hibernate.Hibernate
import org.hibernate.Session
import org.springframework.transaction.TransactionStatus
import spock.lang.Specification

@Slf4j
@Integration
class AuditUpdateSpec extends Specification {

    void setup() {
        Author.withNewTransaction {
            AuditLogContext.withoutAuditLog {
                Book.where {}.deleteAll()
                Author.where {}.deleteAll()
                Publisher.where {}.deleteAll()
                Heliport.where {}.deleteAll()

                def author = new Author(name: "Aaron", age: 37, famous: true)
                author.addToBooks(new Book(title: 'Hunger Games', description: 'Blah', pages: 400))
                author.addToBooks(new Book(title: 'Catching Fire', description: 'Blah', pages: 500))
                author.save(flush: true, failOnError: true)

                def publisher = new Publisher(code: 'ABC123', name: 'Random House', active: true)
                publisher.save(flush: true, failOnError: true)

                def heliport = new Heliport(code: 'EGLW', name: 'Battersea Heliport')
                heliport.save(flush: true, failOnError: true)
            }
        }
        AuditTrail.withNewTransaction {
            AuditTrail.where {}.deleteAll()
            assert AuditTrail.count() == 0
        }
    }

    void "grouped updates store two changed fields in one row and keep events separate"() {
        when:
        AuditLogContext.withConfig(groupChanges: true, failOnError: true) {
            Author.withNewTransaction {
                def author = Author.findByName('Aaron')
                author.age = 40
                author.famous = false
                author.save(flush: true, failOnError: true)
                author.age = 41
                author.save(flush: true, failOnError: true)
            }
        }

        then:
        def events = AuditTrail.withCriteria { eq('className', 'test.Author') }
        events*.eventName == ['UPDATE', 'UPDATE']
        events.every { it.propertyName == null }
        events.collect { new JsonSlurper().parseText(it.changesJson) }.toSet() == [
            [age: [old: '37', new: '40'], famous: [old: 'true', new: 'false']],
            [age: [old: '40', new: '41']]
        ].toSet()
    }

    void "grouped insert and delete record the changed fields and preserve Unicode"() {
        when:
        AuditLogContext.withConfig(groupChanges: true, failOnError: true) {
            Long id = Author.withNewTransaction {
                new Author(name: 'Søren Ærø', age: 37, famous: true).save(flush: true, failOnError: true).id
            }
            Author.withNewTransaction {
                Author.get(id).delete(flush: true)
            }
        }

        then:
        def events = AuditTrail.withCriteria { eq('className', 'test.Author') }
        events.size() == 2
        events*.eventName.toSet() == ['INSERT', 'DELETE'].toSet()
        events.every { it.propertyName == null && it.changesJson.contains('Søren Ærø') }
        def insert = new JsonSlurper().parseText(events.find { it.eventName == 'INSERT' }.changesJson)
        def deletion = new JsonSlurper().parseText(events.find { it.eventName == 'DELETE' }.changesJson)
        insert.name == [old: null, new: 'Søren Ærø']
        insert.age == [old: null, new: '37']
        deletion.name == [old: 'Søren Ærø', new: null]
        deletion.age == [old: '37', new: null]
    }

    void "grouped updates mask sensitive properties"() {
        when:
        AuditLogContext.withConfig(groupChanges: true, failOnError: true) {
            Author.withNewTransaction {
                def author = Author.findByName('Aaron')
                author.ssn = '987-654-3210'
                author.save(flush: true, failOnError: true)
            }
        }

        then:
        def events = AuditTrail.withCriteria { eq('className', 'test.Author') }
        events.size() == 1
        new JsonSlurper().parseText(events.first().changesJson).ssn == [old: '**********', new: '**********']
    }

    void "grouping does not add change details to non-verbose events"() {
        when:
        AuditLogContext.withConfig(groupChanges: true, verbose: false, failOnError: true) {
            Author.withNewTransaction {
                def author = Author.findByName('Aaron')
                author.age = 40
                author.save(flush: true, failOnError: true)
            }
        }

        then:
        def events = AuditTrail.withCriteria { eq('className', 'test.Author') }
        events.size() == 1
        events.first().eventName == 'UPDATE'
        events.first().propertyName == null
        events.first().changesJson == null
    }
    void "Test persistedObjectVersion in update logging"() {
        when:
        Author.withNewTransaction {
            def author = Author.findByName("Aaron")
            author.age = 40
        }

        then:
        def events = AuditTrail.withCriteria { eq('className', 'test.Author') }
        events.size() == 1

        AuditTrail first = events.find { it.propertyName == 'age' }
        first.persistedObjectVersion == 0
        first.oldValue == "37"
        first.newValue == "40"
        first.eventName == "UPDATE"
    }

    void "Test false/null differentiation"() {
        when:
        Author.withNewTransaction {
            def author = Author.findByName("Aaron")
            author.famous = false
        }

        then:
        def events = AuditTrail.withCriteria { eq('className', 'test.Author') }
        events.size() == 1

        def first = events.find { it.propertyName == 'famous' }
        first.oldValue == 'true'
        first.newValue == 'false'
        first.eventName == 'UPDATE'
    }

    void "Test persistedObjectVersion in update logging for domain class without version"() {
        when:
        Heliport.withNewTransaction {
            def heliport = Heliport.findByCode('EGLW')
            heliport.name = "London Heliport"
        }

        then:
        def events = AuditTrail.withCriteria { eq('className', 'test.Heliport') }
        events.size() == 1

        def first = events.find { it.propertyName == 'name' }
        first.persistedObjectVersion == null
    }

    void "Test update to-one association"() {
        when:
        Author.withNewTransaction {
            def author = Author.findByName("Aaron")
            author.publisher = Publisher.findByName("Random House")
        }

        then:
        def events = AuditTrail.withCriteria { eq('className', 'test.Author') }
        events.size() == 1

        def first = events.find { it.propertyName == 'publisher' }
        first.oldValue == null
        first.newValue ==~ /\[id:ABC123\|Random House]test\.Publisher : \d+/
        first.eventName == "UPDATE"
    }

    void "Test masked to-one association is not converted"() {
        given:
        Long newPublisherId = Publisher.withNewTransaction {
            AuditLogContext.withoutAuditLog {
                def author = Author.findByName("Aaron")
                author.publisher = Publisher.findByName("Random House")
                author.save(flush: true, failOnError: true)
                new Publisher(code: 'XYZ789', name: 'Penguin', active: true).save(flush: true, failOnError: true).id
            }
        }

        when:
        List<Boolean> initialized = Author.withNewTransaction {
            def author = Author.findByName("Aaron")
            def oldPublisher = author.publisher
            def newPublisher = Publisher.load(newPublisherId)
            AuditLogContext.withConfig(mask: ['publisher']) {
                author.publisher = newPublisher
                author.save(flush: true, failOnError: true)
            }
            [Hibernate.isInitialized(oldPublisher), Hibernate.isInitialized(newPublisher)]
        }

        then: "the mask is logged without initializing either publisher"
        initialized == [false, false]

        def events = AuditTrail.withCriteria { eq('className', 'test.Author') }
        events.size() == 1

        def first = events.first()
        first.propertyName == 'publisher'
        first.oldValue == '**********'
        first.newValue == '**********'
    }

    void "Test verboseEvents given as names"() {
        when:
        Author.withNewTransaction {
            AuditLogContext.withConfig(verbose: false, verboseEvents: ['UPDATE']) {
                def author = Author.findByName("Aaron")
                author.age = 50
                author.famous = false
                author.save(flush: true, failOnError: true)
            }
        }

        then: "one row for each changed property"
        def events = AuditTrail.withCriteria { eq('className', 'test.Author') }
        events*.propertyName.sort() == ['age', 'famous']
    }

    void "Test ignoreEvents given as names"() {
        when:
        Author.withNewTransaction {
            AuditLogContext.withConfig(ignoreEvents: ['UPDATE']) {
                def author = Author.findByName("Aaron")
                author.age = 50
                author.save(flush: true, failOnError: true)
            }
        }

        then:
        AuditTrail.withCriteria { eq('className', 'test.Author') }.empty
    }

    void "Test two saves, one flush"() {
        when:
        Author.withNewTransaction {
            def author = Author.findByName("Aaron")
            author.age = 40
            author.save(failOnError: true)
            author.age = 50
        }

        then:
        def events = AuditTrail.withCriteria { eq('className', 'test.Author') }
        events.size() == 1

        def first = events.find { it.propertyName == 'age' }
        first.oldValue == "37"
        first.newValue == "50"
        first.eventName == "UPDATE"
    }

    void "Test conditional logging disabled"() {
        when:
        Publisher.withNewTransaction {
            def publisher = Publisher.findByName("Random House")
            publisher.name = "Spring"
            publisher.active = false
        }

        then:
        def events = AuditTrail.withCriteria { eq('className', 'test.Publisher') }
        events.size() == 0
    }

    void "Test conditional logging enabled"() {
        when:
        Publisher.withNewTransaction {
            def publisher = Publisher.findByName("Random House")
            publisher.name = "Spring"
            publisher.active = true
        }

        then:
        def events = AuditTrail.withCriteria { eq('className', 'test.Publisher') }
        events.size() == 1

        def first = events.first()
        first.persistedObjectId == 'ABC123|Spring'
        first.oldValue == 'Random House'
        first.newValue == 'Spring'
        first.propertyName == 'name'
        first.eventName == 'UPDATE'
    }

    void "Test globally ignored properties"() {
        when:
        Author.withNewTransaction {
            def author = Author.findByName("Aaron")
            author.lastUpdatedBy = 'Aaron'
        }

        then: "nothing logged"
        def events = AuditTrail.withCriteria { eq('className', 'test.Author') }
        events.size() == 0
    }

    void "Test excluded properties via context"() {
        when:
        Author.withNewTransaction {
            def author = Author.findByName("Aaron")
            AuditLogContext.withConfig(excluded: ['name', 'famous', 'lastUpdate']) {
                author.age = 50
                author.famous = false
                author.name = 'Bob'
                author.save(flush: true, failOnError: true)
            }
        }

        then: "ignored properties not logged"
        def events = AuditTrail.withCriteria { eq('className', 'test.Author') }

        events.size() == 1

        def first = events.find { it.propertyName == 'age' }
        first.persistedObjectVersion == 0
    }

    void "Test included properties via context"() {
        when:
        Author.withNewTransaction {
            def author = Author.findByName("Aaron")
            AuditLogContext.withConfig(included: ['name', 'famous']) {
                author.age = 50
                author.famous = false
                author.name = 'Bob'
                author.save(flush: true, failOnError: true)
            }
        }

        then: "only properties in auditableProperties are logged"
        def events = AuditTrail.withCriteria { eq('className', 'test.Author') }

        events.size() == 2

        ['name', 'famous'].each { name ->
            assert events.find { it.propertyName == name }, "${name} was not logged"
        }
    }

    void "Test included properties overrides excluded"() {
        when:
        Author.withNewTransaction {
            def author = Author.findByName("Aaron")
            AuditLogContext.withConfig(included: ['name', 'famous', 'lastUpdated'], excluded: ['name', 'famous']) {
                author.age = 50
                author.famous = false
                author.name = 'Bob'
                author.save(flush: true, failOnError: true)
            }
        }

        then: "only properties in auditableProperties are logged"
        def events = AuditTrail.withCriteria { eq('className', 'test.Author') }

        events.size() == 2

        ['name', 'famous'].each { name ->
            assert events.find { it.propertyName == name }, "${name} was not logged"
        }
    }
}
